<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { Layers3, Play } from 'lucide-vue-next'
import { api, ApiError, type RecordData } from '../api'

import { agentName, type BatchAnswer, type VerificationTarget } from '../modules/failureTracking'
import { agentSource } from '../modules/agentSources'
import ServiceEvidence from './ServiceEvidence.vue'
type Row = { id: string; title: string; updated_at: string; verification_target?: VerificationTarget | null }
type Summary = { id: string; agent_name: string; created_at: string; total: number }
type Item = BatchAnswer & {
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'CALL_ERROR'; error_code?: string; duration_ms?: number
  verdict?: 'PASS' | 'FAIL'; truncated?: boolean; advice?: string; template?: string
}
const props = defineProps<{ projectId: string; agents: RecordData[]; cases: Row[]; rows: Row[]; busy: boolean }>()
const emit = defineEmits<{ clear: []; review: [item: Item] }>()
const batchId = defineModel<string>('batchId', {required:true})
const submitting = defineModel<boolean>('submitting', {required:true})
const path = '/failure-cases/retest-batches'
const agent = ref(''), error = ref(''), loading = ref(false), expanded = ref(true)
const linked = ref(false)
const incompatible = computed(() => linked.value && props.cases.some(row =>
  !row.verification_target || row.verification_target.target_agent_id !== agent.value))
watch(() => props.cases.length, n => { if (!n) linked.value = false })
const batches = ref<Summary[]>([]), items = ref<Item[]>([])
const titles = computed(() => new Map(props.rows.map(row => [row.id, row.title])))
const answered = computed(() => items.value.filter(i => i.status === 'SUCCEEDED').length)
const failed = computed(() => items.value.filter(i => i.status === 'CALL_ERROR').length)
const done = computed(() => answered.value + failed.value)
const reviewed = computed(() => items.value.filter(i => i.verdict).length)
const labels = { QUEUED:'排队中', RUNNING:'调用中', SUCCEEDED:'待人工判定', CALL_ERROR:'调用失败' }
let timer: number | undefined, generation = 0, disposed = false
let attempt: { signature:string; key:string } | undefined
onUnmounted(() => { disposed = true; generation++; window.clearTimeout(timer) })

async function show(id: string) {
  const token = ++generation
  window.clearTimeout(timer)
  if (id !== batchId.value) items.value = []
  batchId.value = id; error.value = ''; expanded.value = true
  async function poll() {
    try {
      const result = await api(path + '/' + encodeURIComponent(id))
      if (token !== generation) return
      items.value = result.items
      if (done.value < items.value.length) timer = window.setTimeout(poll, 750)
    } catch (e) {
      if (token === generation) error.value = '进度读取失败：' + (e as Error).message
    }
  }
  await poll()
}
async function load() {
  loading.value = true; error.value = ''
  try {
    batches.value = await api(path + '?project_id=' + encodeURIComponent(props.projectId))
    if (!disposed && batches.value.length) await show(batchId.value || batches.value[0].id)
  } catch (e) { error.value = (e as Error).message }
  finally { loading.value = false }
}
async function start() {
  if (submitting.value || props.busy || !agent.value || !props.cases.length || incompatible.value) return
  submitting.value = true; error.value = ''
  const data = { project_id: props.projectId, agent_id: agent.value,
    cases: props.cases.map(row => ({id:row.id, case_updated_at:row.updated_at, ...(linked.value && row.verification_target)})) }
  try {
    const signature = JSON.stringify(data)
    if (attempt?.signature !== signature) attempt = {signature, key:crypto.randomUUID()}
    const batch = await api(path, 'POST', {...data, request_id:attempt.key})
    if (disposed) return
    attempt = undefined
    batches.value = [{...batch, total:data.cases.length}, ...batches.value.filter(b => b.id !== batch.id)]
    emit('clear')
    await show(batch.id)
  } catch (e) {
    if (e instanceof ApiError) attempt = undefined
    error.value = e instanceof ApiError && e.status === 409 ? '案例已变化，请刷新列表并重新核对选择。' : (e as Error).message
  } finally { submitting.value = false }
}
onMounted(load)
</script>

<template>
  <section class="panel batch" aria-label="批量复测">
    <div class="bar">
      <h2><Layers3 :size="17"/>批量复测</h2>
      <span>已选 {{ cases.length }} / 20 条</span>
      <button v-if="cases.length" class="text-button" :disabled="submitting" @click="emit('clear')">清空选择</button>
      <select v-model="agent" aria-label="批量复测 Agent" :disabled="submitting || !agents.length">
        <option disabled value="">{{ agents.length ? '选择复测 Agent' : '请先配置 Agent' }}</option>
        <option v-for="a in agents" :key="a.id" :value="a.id">{{ a.name }} · {{ agentSource(a.adapter) }} · v{{ a.version }} · {{ a.id }}</option>
      </select>
      <button class="button primary" :disabled="busy || loading || submitting || !cases.length || !agent || incompatible" @click="start">
        <Play :size="14"/>{{ submitting ? '正在提交…' : '开始批量复测' }}
      </button>
    </div>
    <p class="hint">勾选已确认且填写了通过标准的案例。每条调用一次，收到回答后逐条人工判定。</p>
    <label v-if="cases.length" class="link-check"><input type="checkbox" v-model="linked" :disabled="submitting">验证本次修复</label>
    <template v-if="linked">
      <p v-if="incompatible" class="hint">请仅勾选待验证或已验证的案例，并选择它们共同的目标 Agent。</p>
      <p v-for="row in cases" :key="row.id" class="hint">{{ row.title }} ·
        <template v-if="row.verification_target">{{ agentName(agents, row.verification_target.target_agent_id) }} · 目标版本 {{ row.verification_target.target_version }} · {{ row.verification_target.round_id }}</template>
        <template v-else>无可验证的轮次</template>
      </p>
    </template>
    <div v-if="error" class="error-box" role="alert">{{ error }} <button class="text-button" :disabled="submitting" @click="load">刷新批次</button></div>
    <div v-if="batches.length" class="results">
      <div class="bar">
        <strong>我的复测批次</strong>
        <select :value="batchId" aria-label="我的复测批次" :disabled="submitting" @change="show(($event.target as HTMLSelectElement).value)">
          <option v-for="b in batches" :key="b.id" :value="b.id">{{ new Date(b.created_at).toLocaleString('zh-CN',{hour12:false}) }} · {{ b.agent_name }} · {{ b.total }} 条</option>
        </select>
        <button class="text-button" :aria-expanded="expanded" @click="expanded = !expanded">{{ expanded ? '收起进度' : '展开进度' }}</button>
      </div>
      <div v-if="items.length" class="batch-progress" role="status">
        <span>已完成 {{ done }}/{{ items.length }}</span>
        <progress :value="done" :max="items.length" aria-label="调用进度" />
        <span>已取得回答 {{ answered }} · 调用失败 {{ failed }} · 已判定 {{ reviewed }}</span>
      </div>
      <div v-if="expanded && items.length" class="table-wrap">
        <table aria-label="批量复测进度">
          <thead><tr><th>案例</th><th>调用状态</th><th>实际回答 / 异常</th><th>耗时</th><th>操作</th></tr></thead>
          <tbody><tr v-for="item in items" :key="item.id">
            <td>{{ titles.get(item.failure_case_id) || item.failure_case_id }}
              <p v-if="item.round_id" class="hint">目标版本 {{ item.target_version }}
                <template v-if="item.status === 'SUCCEEDED'"> · {{ item.actual_version ? '实际版本 ' + item.actual_version : '版本未核实' }}
                  <span v-if="item.actual_version !== item.target_version">（仅留历史）</span></template>
              </p>
            </td>
            <td><span class="pill" :class="item.verdict === 'PASS' ? 'success' : item.verdict === 'FAIL' || item.status === 'CALL_ERROR' ? 'danger' : item.status === 'QUEUED' ? 'neutral' : 'info'">
              {{ item.verdict ? '已判定 · ' + (item.verdict === 'PASS' ? '通过' : '失败') : labels[item.status] }}
            </span></td>
            <td><div class="output">{{ item.actual_output || item.error_code || '—' }}</div>
              <details v-if="item.template"><summary>查看客服调用链路</summary><ServiceEvidence :result="item"/></details>
              <small v-if="item.truncated" class="warning-text">回答已截断</small><small v-if="item.advice">{{ item.advice }}</small></td>
            <td class="nowrap">{{ item.duration_ms == null ? '—' : item.duration_ms + ' ms' }}</td>
            <td><button v-if="item.actual_output && !item.verdict" class="text-button" :disabled="busy || submitting" @click="emit('review', item)">人工判定</button><span v-else>—</span></td>
          </tr></tbody>
        </table>
      </div>
    </div>
  </section>
</template>

<style scoped>
.batch { padding: 18px 22px; font-size: 12px; color: #526383; }
.bar, h2, .batch-progress { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
h2 { color: #243558; font-size: 15px; gap: 7px; }
h2 svg { color: #526de9; }
select { max-width: 100%; margin-left: auto; }
.hint { margin-top: 10px; line-height: 1.7; overflow-wrap: anywhere; }
.link-check { display: inline-flex; align-items: center; gap: 6px; margin: 10px 0 0; }
.link-check input { width: 16px; height: 16px; }
.results { border-top: 1px solid var(--line); margin-top: 16px; padding-top: 12px; }
.batch-progress { margin: 14px 0 6px; }
progress { flex: 1 1 90px; height: 8px; accent-color: #526de9; }
th, td { padding: 12px 10px; max-width: 260px; overflow-wrap: anywhere; }
.output { white-space: pre-wrap; overflow-y: auto; max-height: 100px; min-width: 140px; }
@media (max-width: 740px) { select { width: 100%; } }
</style>
