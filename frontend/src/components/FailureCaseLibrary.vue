<script setup lang="ts">
import { agentSource } from '../modules/agentSources'
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ChartColumn, ClipboardList, List } from 'lucide-vue-next'
import { api, ApiError, type RecordData } from '../api'
import type { AnalyticsView } from '../modules/failureAnalytics'
import { agentName, categoryLabel, effects, type ReasonReview, type VerificationTarget, type Answer, type BatchAnswer } from '../modules/failureTracking'
import FailureAnalytics from './FailureAnalytics.vue'
import FailureTracking from './FailureTracking.vue'
import FailureTrackingDetail from './FailureTrackingDetail.vue'
import RetestSuggestion, { type Suggestion } from './RetestSuggestion.vue'
import RetestFetch from './RetestFetch.vue'
import BatchRetest from './BatchRetest.vue'
import FailureReasonDraft from './FailureReasonDraft.vue'
import ReasonEvidence from './ReasonEvidence.vue'

type Summary = { updated_at: string; retest_blocker?: string | null; id: string; title: string; created_at: string; status: string; source_type?: string | null; verification_target?: VerificationTarget | null }
type FailureCase = Summary & {
  reason_review?: ReasonReview
  input: string; actual_answer?: string | null; source_run_id?: string | null; source_result_id?: string | null; failure_reason: string | null; reference_answer: string | null; pass_criteria?: string | null; updated_at: string }
type Retest = Partial<VerificationTarget> & {
  agent_id?: string; actual_version?: string; version_source?: string; tested_at?: string
  verification_effect?: keyof typeof effects
  ai_suggestion?: Suggestion & { edited: boolean }
  call_id?: string; agent_name?: string; source?: string; duration_ms?: number; finished_at?: string
  id: string; actual_output: string; verdict: 'PASS' | 'FAIL'; reason: string
  reference_snapshot: string; criteria_snapshot: string; created_at: string; created_by: string
}
const props = defineProps<{ projectId: string; canEdit: boolean; canRun: boolean; agents: RecordData[]; initialCaseId?: string }>()
const emit = defineEmits<{ opened: [] }>()
const rows = ref<Summary[]>([]), selected = ref<FailureCase | null>(null)
const checked = ref<string[]>([]), batchId = ref(''), submittingBatch = ref(false)
const eligible = computed(() => rows.value.filter(row => row.retest_blocker === null && row.updated_at))
const chosen = computed(() => checked.value.map(id => eligible.value.find(row => row.id === id)!).filter(Boolean))
const batchReview = ref('')
const mode = ref<'list' | 'detail' | 'create' | 'edit'>('list')
const analyticsView = defineModel<AnalyticsView>('analyticsView', { required: true })
type Tab = 'cases' | 'analytics' | 'tracking'
const tab = ref<Tab>('cases')
const trackingView = ref({ status: '', page: 1 })
const trackingSaving = ref(false)
const trackingPanel = ref<InstanceType<typeof FailureTrackingDetail>>()
const returnLabels = { cases: '返回列表', analytics: '返回看板', tracking: '返回修复跟踪' }
const showingList = computed(() => mode.value === 'list' && tab.value === 'cases')
const showingAnalytics = computed(() => mode.value === 'list' && tab.value === 'analytics')
const draftingReason = ref(false)
const busy = ref(false), error = ref(''), notice = ref('')
const emptyForm = () => ({ title: '', input: '', actual_answer: '', failure_reason: '', reference_answer: '', pass_criteria: '' })
const form = ref(emptyForm())
const history = ref<Retest[]>([]), historyError = ref('')
const filterTarget = ref(''), evidenceId = ref('')
const targetKey = (r: Retest) => JSON.stringify([r.agent_id, r.actual_version, r.actual_version ? null : r.target_version])
const targetLabel = (r: Retest) => r.agent_id
  ? (r.agent_name || r.agent_id) + ' · ' + (r.actual_version || '版本未核实' + (r.target_version ? '（目标 ' + r.target_version + '）' : ''))
  : '未指定目标'
const historyTargets = computed(() => new Map(history.value.map(r => [targetKey(r), targetLabel(r)])))
const visibleHistory = computed(() => history.value.filter(r => !filterTarget.value || targetKey(r) === filterTarget.value))
const verification = ref<VerificationTarget | null>(null), reportedVersion = ref(''), effect = ref('')
const manual = ref({ version: '', tested: '', confirmed: false })
const retestForm = ref<HTMLFormElement>()
let requestId = ''
function useNow() {
  const now = new Date()
  manual.value.tested = new Date(now.getTime() - now.getTimezoneOffset() * 60000).toISOString().slice(0, -1)
}
watch(() => [manual.value.tested, manual.value.version], () => { manual.value.confirmed = false })
async function showEvidence(id: string) {
  if (!history.value.some(r => r.id === id)) await loadHistory()
  filterTarget.value = ''
  evidenceId.value = id
  await nextTick()
  const el = document.getElementById('retest-' + id)
  if (!el) { historyError.value = '无法定位关联复测，请重新加载历史。'; return }
  const detail = el.querySelector('details')
  if (detail) detail.open = true
  el.focus({ preventScroll: true })
  el.scrollIntoView({ block: 'start' })
}
function openEvidence(caseId: string, id: string) {
  void action(async () => { await open(caseId); await showEvidence(id) })
}
const latest = computed(() => history.value[0])
const basisChanged = computed(() => latest.value && selected.value && (
  latest.value.reference_snapshot !== selected.value.reference_answer ||
  latest.value.criteria_snapshot !== selected.value.pass_criteria
))
const retestPath = () => '/failure-cases/' + encodeURIComponent(selected.value!.id) + '/retests'
const fetching = ref(false)
const draft = ref<{ call_id?: string; actual_output: string; verdict: string; reason: string; case_updated_at: string } | null>(null)
const suggestion = ref<Suggestion | null>(null), analyzing = ref(false)
function adoptSuggestion() {
  if (!draft.value || !suggestion.value || suggestion.value.verdict === 'REVIEW') return
  draft.value.verdict = suggestion.value.verdict
  draft.value.reason = suggestion.value.reason
}
// A recommendation applies only to the exact output and criteria the model saw.
watch(() => [draft.value?.actual_output, draft.value?.call_id, draft.value?.case_updated_at], () => {
  if (!suggestion.value) return
  if (draft.value) {
    draft.value.verdict = ''
    if (draft.value.reason === suggestion.value.reason) draft.value.reason = ''
  }
  suggestion.value = null
})
const retestError = ref(''), stale = ref(false), savedRetest = ref(false)
const prerequisite = computed(() => {
  const record = selected.value
  if (record?.status !== 'CONFIRMED' || !record.reference_answer?.trim()) return '请先编辑案例，确认参考答案。'
  if (!record.pass_criteria?.trim()) return '请先编辑案例，补充通过标准。'
  return ''
})
const verdictText = (value: Retest['verdict']) => value === 'PASS' ? '通过' : '失败'
const comparison = computed(() => {
  const [current, previous] = history.value
  if (!previous) return ''
  if (targetKey(current) !== targetKey(previous))
    return (previous.verdict === 'PASS' && current.verdict === 'FAIL' ? '通过后再次失败，' : '') + '目标不同，不可直接比较。'
  if (current.criteria_snapshot !== previous.criteria_snapshot || current.reference_snapshot !== previous.reference_snapshot)
    return '最近两次的判断依据不同，请展开记录核对。'
  return previous.verdict === 'PASS' && current.verdict === 'FAIL' ? '通过后再次失败' : ''
})
const time = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
const status = (value: string) => value === 'CONFIRMED' ? '已确认' : value === 'PENDING_CONFIRMATION' ? '待确认' : value
const pending = computed(() => selected.value?.status === 'PENDING_CONFIRMATION')
const source = (value?: string | null) => value === 'MANUAL' ? '手动录入' : value === 'EVALUATION_IMPORT' ? '评测结果导入' : '未记录'
async function action(work: () => Promise<void>) {
  if (busy.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try { await work() } catch (e) { error.value = (e as Error).message } finally { busy.value = false }
}
async function loadList() {
  rows.value = await api('/failure-cases?project_id=' + encodeURIComponent(props.projectId))
  checked.value = checked.value.filter(id => eligible.value.some(row => row.id === id))
  mode.value = 'list'
}
function changeTab(next: Tab) {
  if (tab.value === next || busy.value || submittingBatch.value) return
  tab.value = next
  error.value = ''; notice.value = ''
  if (next === 'cases') void action(loadList)
}
function moveTab(event: KeyboardEvent) {
  if (busy.value || submittingBatch.value) return
  const tabs = Array.from((event.currentTarget as HTMLElement).querySelectorAll<HTMLButtonElement>('[role=tab]'))
  const index = tabs.indexOf(event.target as HTMLButtonElement)
  const other = tabs[(index + (event.key === 'ArrowLeft' ? -1 : 1) + tabs.length) % tabs.length]
  other.focus()
  other.click()
}
function backToLibrary() {
  if (tab.value === 'cases') return action(loadList)
  selected.value = null; history.value = []; mode.value = 'list'
  error.value = ''; notice.value = ''
}
function create() {
  form.value = emptyForm()
  selected.value = null; error.value = ''; notice.value = ''; mode.value = 'create'
}
async function open(id: string) {
  selected.value = await api('/failure-cases/' + encodeURIComponent(id))
  mode.value = 'detail'
  if (tab.value !== 'cases') window.scrollTo(0, 0)
  draft.value = null; savedRetest.value = false; batchReview.value = ''
  await loadHistory()
  // The timeline above the form can change its position as the detail page loads.
  await nextTick()
  await trackingPanel.value?.ready()
}
async function loadHistory() {
  history.value = []; historyError.value = ''
  filterTarget.value = ''; evidenceId.value = ''
  try { history.value = await api(retestPath()) }
  catch (e) { historyError.value = '复测历史加载失败：' + (e as Error).message }
}
function startRetest(target: VerificationTarget | null = null) {
  if (!selected.value || prerequisite.value) return
  verification.value = target
  requestId = target ? crypto.randomUUID() : ''
  manual.value = { version: '', tested: '', confirmed: false }
  reportedVersion.value = effect.value = ''
  suggestion.value = null
  batchReview.value = ''
  draft.value = { actual_output: '', verdict: '', reason: '', case_updated_at: selected.value.updated_at }
  stale.value = false; savedRetest.value = false; retestError.value = ''; notice.value = ''
  if (target) void nextTick(() => retestForm.value?.scrollIntoView({ block: 'start' }))
}
function applyAnswer(call: Answer | null) {
  if (!draft.value) return
  reportedVersion.value = call?.actual_version || ''
  manual.value = { version: '', tested: '', confirmed: false }
  draft.value.actual_output = call?.actual_output ?? ''
  draft.value.call_id = call?.id
  draft.value.verdict = ''; draft.value.reason = ''; retestError.value = ''
}
async function reviewAnswer(item: BatchAnswer) {
  await open(item.failure_case_id)
  if (history.value.some(row => row.call_id === item.id)) {
    notice.value = '这条回答已判定，请查看复测历史。'
    return
  }
  if (prerequisite.value) return
  startRetest(item.round_id && item.target_agent_id && item.target_version
    ? { round_id: item.round_id, target_agent_id: item.target_agent_id, target_version: item.target_version } : null)
  batchReview.value = item.agent_name
  applyAnswer(item)
}
async function refreshCriteria() {
  if (!selected.value || !draft.value) return
  const record: FailureCase = await api('/failure-cases/' + encodeURIComponent(selected.value.id))
  selected.value = record
  await trackingPanel.value?.refresh()
  if (verification.value) {
    draft.value = null
    notice.value = '已刷新进度。请从当前目标重新发起验证。'
    await loadHistory()
    trackingPanel.value?.$el.scrollIntoView({ block: 'start' })
    return
  }
  draft.value.case_updated_at = record.updated_at
  draft.value.verdict = ''
  stale.value = false
  retestError.value = '已刷新案例，请核对最新参考答案和通过标准，重新选择结果。'
  await loadHistory()
}
async function saveRetest() {
  await action(async () => {
    const data = draft.value
    if (!data || fetching.value || analyzing.value || stale.value || prerequisite.value) return
    if (!data.actual_output.trim() || !data.verdict || !data.reason.trim()) {
      retestError.value = '请填写本次实际输出和判断原因，并选择复测结果。'
      return
    }
    retestError.value = ''
    const target = verification.value
    const actual = manual.value
    if (target && !data.call_id && (!actual.confirmed || actual.version !== target.target_version || !actual.tested)) {
      retestError.value = '请核对目标，填写一致的实际测试版本和本地测试时间，并勾选确认。'
      return
    }
    try {
      const result: Retest = await api(retestPath(), 'POST', { ...data, suggestion_id: suggestion.value?.id,
        ...target, request_id: target ? requestId : undefined,
        ...(target && !data.call_id && { actual_version: actual.version, tested_at: new Date(actual.tested).toISOString(), manual_confirmed: actual.confirmed }),
      })
      effect.value = result.verification_effect ? effects[result.verification_effect] : ''
    }
    catch (e) {
      if (e instanceof ApiError && e.code === 'ALREADY_REVIEWED') {
        draft.value = null; notice.value = e.message; await Promise.all([loadHistory(), trackingPanel.value?.refresh()]); return
      }
      stale.value = e instanceof ApiError && e.status === 409
      retestError.value = (e as Error).message
      return
    }
    draft.value = null; savedRetest.value = true
    await Promise.all([loadHistory(), target && trackingPanel.value?.refresh()])
  })
}
function reasonConfirmed(record: Pick<FailureCase, 'updated_at' | 'failure_reason'>) {
  if (selected.value) Object.assign(selected.value, record)
  void trackingPanel.value?.refresh()
  notice.value = '失败原因已确认并保存。'
  error.value = ''
}
function edit() {
  if (!selected.value) return
  const record = selected.value
  form.value = { title: record.title, input: record.input, actual_answer: record.actual_answer ?? '', failure_reason: record.failure_reason ?? '', reference_answer: record.reference_answer ?? '', pass_criteria: record.pass_criteria ?? '' }
  savedRetest.value = false
  mode.value = 'edit'; notice.value = ''; error.value = ''
}
async function save() {
  await action(async () => {
    const creating = mode.value === 'create'
    const fields = creating ? ['title', 'input', 'actual_answer', 'reference_answer'] as const : ['reference_answer'] as const
    if (fields.some(key => !form.value[key].trim())) throw new Error('请填写所有必填项，不能只输入空白。')
    if (creating) {
      await api('/failure-cases', 'POST', { ...form.value, project_id: props.projectId })
      // Return to the list with a fresh database query, not a local array append.
      mode.value = 'list'
      notice.value = '案例已保存。'
      try { await loadList() } catch (e) { throw new Error('案例已保存，但列表加载失败，请点击刷新列表。' + (e as Error).message) }
    } else {
      selected.value = await api('/failure-cases/' + selected.value!.id, 'PUT', {
        case_updated_at: selected.value!.updated_at,
        failure_reason: form.value.failure_reason, reference_answer: form.value.reference_answer,
        pass_criteria: form.value.pass_criteria, confirm_reference: pending.value,
      })
      mode.value = 'detail'; notice.value = '修改已保存。'
      await loadHistory()
    }
  })
}
function cancel() { mode.value = mode.value === 'edit' ? 'detail' : 'list'; error.value = '' }
onMounted(() => action(async () => {
  if (!props.initialCaseId) return loadList()
  const caseId = props.initialCaseId
  emit('opened')
  await open(caseId)
}))
</script>

<template>
  <section class="failure-library" :aria-busy="busy">
    <div class="page-heading">
      <div><div class="eyebrow">FAILURE CASE LIBRARY</div><h1>失败案例库</h1>
        <p v-if="showingAnalytics">仅统计本项目收录的案例，不能据此推算 Agent 的整体失败率。</p>
        <p v-else-if="mode === 'list' && tab === 'tracking'">按修复进度查看案例，进入详情分派负责人、提交修复并查看变更记录。</p>
        <p v-else>手动记录失败现场，保留实际回答与人工确认的参考答案。</p>
      </div>
      <div v-if="showingList || mode === 'detail'" class="button-group">
        <button v-if="showingList" class="button" :disabled="busy || submittingBatch" @click="action(loadList)">刷新列表</button>
        <button v-if="showingList && canEdit" class="button primary" :disabled="busy || submittingBatch" @click="create">新增案例</button>
        <button v-if="mode === 'detail'" class="button" :disabled="busy || !!draft || draftingReason || trackingSaving" @click="backToLibrary">{{ returnLabels[tab] }}</button>
        <button v-if="mode === 'detail' && canEdit" class="button primary" :disabled="busy || !!draft || draftingReason || trackingSaving" @click="edit">编辑案例</button>
      </div>
    </div>
    <div v-if="mode === 'list'" class="library-tabs" role="tablist" aria-label="失败案例库视图"
      @keydown.left.prevent="moveTab" @keydown.right.prevent="moveTab">
      <button role="tab" :aria-selected="showingList" :tabindex="showingList ? 0 : -1"
        :disabled="busy || submittingBatch" @click="changeTab('cases')"><List :size="16"/>案例列表</button>
      <button role="tab" :aria-selected="showingAnalytics" :tabindex="showingAnalytics ? 0 : -1"
        :disabled="busy || submittingBatch" @click="changeTab('analytics')"><ChartColumn :size="16"/>分析看板</button>
      <button role="tab" :aria-selected="tab === 'tracking'" :tabindex="tab === 'tracking' ? 0 : -1"
        :disabled="busy || submittingBatch" @click="changeTab('tracking')"><ClipboardList :size="16"/>修复跟踪</button>
    </div>
    <div v-if="error" role="alert" class="error-box">{{ error }}</div>
    <p v-if="notice" role="status" class="save-notice">{{ notice }}</p>
    <p v-if="busy" role="status">正在加载或保存…</p>
    <FailureAnalytics v-if="showingAnalytics" v-model="analyticsView" :project-id="projectId" :busy="busy"
      @open="id => action(() => open(id))" @evidence="openEvidence" />
    <FailureTracking v-if="mode === 'list' && tab === 'tracking'" v-model="trackingView" :project-id="projectId"
      :agents="agents" :busy="busy" @open="id => action(() => open(id))" @evidence="openEvidence" />
    <BatchRetest v-if="canRun && showingList" v-model:batch-id="batchId" v-model:submitting="submittingBatch"
      :project-id="projectId" :agents="agents" :cases="chosen" :rows="rows" :busy="busy"
      @clear="checked = []" @review="item => action(() => reviewAnswer(item))" />
    <section v-if="showingList" class="panel">
      <div class="panel-heading"><h2>案例列表 <span class="count">{{ rows.length }}</span></h2></div>
      <div v-if="!rows.length && !busy && !error" class="empty-state"><h3>还没有失败案例</h3><p>点击“新增案例”，录入第一条失败问题。</p></div>
      <div v-if="rows.length" class="table-wrap"><table aria-label="失败案例列表">
        <thead><tr><th v-if="canRun" class="selection"><input type="checkbox" aria-label="全选可复测案例（最多20条）"
          :disabled="busy || submittingBatch || !eligible.length" :checked="!!checked.length && checked.length === Math.min(20, eligible.length)"
          :indeterminate="checked.length > 0 && checked.length < Math.min(20, eligible.length)"
          @change="checked = ($event.target as HTMLInputElement).checked ? eligible.slice(0,20).map(row => row.id) : []" /></th><th>案例标题</th><th>创建时间</th><th>来源</th><th>当前状态</th><th>操作</th></tr></thead>
        <tbody><tr v-for="row in rows" :key="row.id" :class="{ picked: checked.includes(row.id) }">
          <td v-if="canRun" class="selection"><input v-model="checked" type="checkbox" :value="row.id" :aria-label="'选择案例：' + row.title"
            :disabled="busy || submittingBatch || row.retest_blocker !== null || !row.updated_at || (checked.length >= 20 && !checked.includes(row.id))" /></td>
          <td class="case-title">{{ row.title }}<small v-if="canRun && row.retest_blocker" class="blocker">{{ row.retest_blocker }}</small></td><td class="nowrap">{{ time(row.created_at) }}</td><td>{{ source(row.source_type) }}</td><td><span class="pill" :class="row.status === 'CONFIRMED' ? 'success' : 'warning'">{{ status(row.status) }}</span></td><td><button class="text-button" :disabled="busy || submittingBatch" @click="action(() => open(row.id))">查看详情</button></td></tr></tbody>
      </table></div>
    </section>
    <section v-if="mode === 'detail' && selected" class="panel case-content" aria-label="案例详情">
      <h2>{{ selected.title }}</h2>
      <p class="case-meta">创建时间：{{ time(selected.created_at) }} · 当前状态：{{ status(selected.status) }}</p>
      <p class="case-meta">案例 ID：{{ selected.id }} · 来源：{{ source(selected.source_type) }}</p>
      <p v-if="selected.source_result_id" class="case-meta">来源批次：{{ selected.source_run_id }} · 来源结果：{{ selected.source_result_id }}</p>
      <p class="case-meta">更新时间：{{ time(selected.updated_at) }}</p>
      <h3>输入内容</h3><div class="case-text">{{ selected.input }}</div>
      <h3>失败时的实际回答</h3><div class="case-text">{{ selected.actual_answer || '未记录' }}</div>
      <h3>失败原因</h3><div class="case-text">{{ selected.failure_reason || '暂未填写' }}</div>
      <p v-if="selected.reason_review" class="case-meta">
        {{ selected.reason_review.source === 'AI' ? 'AI 起草 · ' + selected.reason_review.model : '规则演示草稿' }} ·
        {{ selected.reason_review.confirmed_by }} {{ selected.reason_review.edited || selected.reason_review.category_edited || selected.reason_review.tags_edited ? '修改后确认' : '确认' }} · {{ time(selected.reason_review.confirmed_at) }}
      </p>
      <details v-if="selected.reason_review?.original_draft" class="case-meta">
        <summary>查看原建议、依据和确认记录</summary>
        <p>原草稿 · {{ selected.reason_review.original_draft }}</p>
        <template v-if="selected.reason_review.confirmed_category !== undefined">
          <p>主类型 · 建议 {{ categoryLabel(selected.reason_review.suggested_category) }} → 确认时 {{ categoryLabel(selected.reason_review.confirmed_category) }}</p>
          <p>业务场景 · 建议 {{ selected.reason_review.suggested_tags?.join('、') || '无' }} → 确认时 {{ selected.reason_review.confirmed_tags?.join('、') || '无' }}</p>
        </template>
        <ReasonEvidence :proposal="selected.reason_review" />
      </details>
      <h3>{{ pending ? '参考答案（待人工确认）' : '人工确认的参考答案' }}</h3><div class="case-text">{{ selected.reference_answer || '待补充' }}</div>
      <h3>通过标准</h3>
      <div class="case-text">{{ selected.pass_criteria || '尚未填写通过标准' }}</div>
      <FailureReasonDraft v-if="canEdit && !draft" :key="selected.id" :record="selected" :disabled="busy || trackingSaving"
        v-model:active="draftingReason" @confirmed="reasonConfirmed" />
    </section>
    <FailureTrackingDetail v-if="mode === 'detail' && selected" ref="trackingPanel" :key="selected.id" :project-id="projectId"
      :can-verify="canEdit && !draft && !draftingReason" @verify="startRetest" @evidence="showEvidence"
      :case-id="selected.id" :agents="agents" :busy="busy || draftingReason" :prerequisite="prerequisite" v-model:saving="trackingSaving" />
    <section v-if="mode === 'detail' && selected" class="panel case-content" aria-label="手动复测">
      <div class="retest-heading">
        <h2>手动复测</h2>
        <button v-if="canEdit && !draft" class="button primary" :disabled="busy || !!prerequisite || draftingReason" @click="startRetest()">记录复测</button>
      </div>
      <p v-if="canRun && !draft && !prerequisite" class="case-meta">点击「记录复测」，可选择 Agent 自动获取回答，也可以手动录入。</p>
      <p v-if="canEdit && prerequisite" class="case-meta">{{ prerequisite }}</p>
      <p v-if="savedRetest" role="status" class="save-notice">复测记录已保存。{{ effect }}</p>
      <div v-if="historyError" role="alert" class="error-box">{{ historyError }}
        <button class="text-button" :disabled="busy" @click="action(loadHistory)">重新加载历史</button>
      </div>
      <p v-else-if="latest" class="recent">最近复测：{{ verdictText(latest.verdict) }} · {{ time(latest.created_at) }}
        <span v-if="basisChanged" class="pill warning">依据已变化，本次判定仅供历史参考</span>
        <span v-if="comparison" class="pill warning">{{ comparison }}</span>
      </p>
      <p v-else-if="!busy" class="case-meta">未复测</p>
      <form v-if="draft && canEdit" ref="retestForm" aria-label="记录复测" @submit.prevent="saveRetest">
        <fieldset :disabled="busy || analyzing">
          <legend>{{ verification ? '验证本次修复' : '记录复测' }}</legend>
          <p v-if="verification" class="case-meta">目标 {{ agentName(agents, verification.target_agent_id) }} · 目标版本 {{ verification.target_version }} · 轮次 {{ verification.round_id }}</p>
          <p v-else class="case-meta">普通复测仅保存历史，不影响修复进度。</p>
          <p class="case-meta">请按上方通过标准人工判断，允许同义表述。保存后才会新增复测记录。</p>
          <p v-if="batchReview" class="case-meta">批量复测 · {{ batchReview }} · 请核对当前参考答案和通过标准</p>
          <RetestFetch v-else-if="canRun" :agents="agents" :case-id="selected.id" :version="draft.case_updated_at" :target="verification"
            :blocked="!!draft.actual_output || !!draft.reason || !!draft.verdict || !!prerequisite || stale"
            @running="fetching = $event" @answer="applyAnswer" @stale="stale = true" />
          <fieldset :disabled="fetching">
          <div v-if="verification && !draft.call_id" class="declaration">
            <strong>手动录入 · 人工声明</strong>
            <div class="evidence-fields">
              <label>实际测试版本<input v-model="manual.version" maxlength="200" required placeholder="填写实际测试的版本"></label>
              <label>实际测试时间（本地）<input type="datetime-local" step="0.001" v-model="manual.tested" required></label>
              <button type="button" class="text-button" @click="useNow">使用当前时间</button>
            </div>
            <label class="confirm-target"><input v-model="manual.confirmed" type="checkbox" required>
              我确认已在上述时间测试本轮目标 {{ agentName(agents, verification.target_agent_id) }}，实际版本与目标一致。</label>
          </div>
          <p v-if="draft.call_id && verification" class="case-meta" role="status">
            {{ reportedVersion ? '服务返回版本 ' + reportedVersion : '版本未核实' }}
            <span v-if="reportedVersion !== verification.target_version" class="pill warning">仅留历史，不改变修复进度</span>
          </p>
          <label>本次实际输出<textarea v-model="draft.actual_output" :readonly="!!draft.call_id" required maxlength="10000" rows="4" placeholder="粘贴本次完整回答"></textarea></label>
          <RetestSuggestion v-if="!stale && !prerequisite" v-model="suggestion" v-model:running="analyzing"
            :case-id="selected.id" :version="draft.case_updated_at" :output="draft.actual_output" :call-id="draft.call_id"
            :round-id="verification?.round_id" :can-adopt="!draft.verdict && !draft.reason" @adopt="adoptSuggestion" @stale="stale = true; retestError = $event" />
          <label>复测结果<select v-model="draft.verdict" required>
            <option disabled value="">请选择</option><option value="PASS">通过</option><option value="FAIL">失败</option>
          </select></label>
          <label>判断原因<textarea v-model="draft.reason" required maxlength="10000" rows="3" placeholder="说明满足或未满足哪些条件"></textarea></label>
          <p v-if="retestError" class="error-box" role="alert">{{ retestError }}</p>
          <div class="button-group">
            <button v-if="stale" class="button primary" type="button" @click="action(refreshCriteria)">{{ verification ? '放弃本次填写并刷新进度' : '刷新案例并重新核对' }}</button>
            <button v-else class="button primary" type="submit" :disabled="!!prerequisite">保存复测</button>
            <button class="button secondary" type="button" @click="draft = null">取消</button>
          </div>
          </fieldset>
        </fieldset>
      </form>
      <template v-if="history.length">
        <h3>复测历史 · {{ history.length }} 次</h3>
        <label v-if="historyTargets.size > 1">按 Agent 和版本查看
          <select v-model="filterTarget"><option value="">全部目标</option>
            <option v-for="[key, label] in historyTargets" :key="key" :value="key">{{ label }}</option>
          </select>
        </label>
        <ol aria-label="复测历史" class="retest-list">
          <li v-for="item in visibleHistory" :key="item.id" :id="'retest-' + item.id" tabindex="-1" :class="{ evidence: item.id === evidenceId }">
            <div class="retest-meta"><span class="pill" :class="item.verdict === 'PASS' ? 'success' : 'danger'">{{ verdictText(item.verdict) }}</span>
              <time :datetime="item.created_at">提交于 {{ time(item.created_at) }}</time> · {{ item.created_by }}
              <strong>{{ item.verification_effect ? effects[item.verification_effect] : '普通复测' }}</strong>
            </div>
            <dl>
              <template v-if="item.agent_id"><dt>测试目标</dt><dd>{{ targetLabel(item) }}{{ item.version_source === 'DECLARED' ? ' · 人工声明' : '' }}</dd></template>
              <template v-if="item.round_id"><dt>修复轮次</dt><dd>{{ item.round_id }} · 目标版本 {{ item.target_version }}</dd></template>
              <template v-if="item.tested_at || item.finished_at"><dt>实际测试时间</dt><dd>{{ time((item.tested_at || item.finished_at)!) }}</dd></template>
              <template v-if="item.call_id"><dt>回答来源</dt><dd>{{ item.agent_name }} · {{ item.source === 'SIMULATED' ? '模拟 Agent' : agentSource(item.source) }} · {{ item.duration_ms }} ms</dd></template>
              <dt>本次实际输出</dt><dd>{{ item.actual_output }}</dd>
              <dt>判断原因</dt><dd>{{ item.reason }}</dd>
            </dl>
            <details><summary>查看当时的判断依据</summary>
              <dl v-if="item.ai_suggestion">
                <dt>AI 原建议</dt><dd>{{ item.ai_suggestion.verdict === 'REVIEW' ? '待核实' : verdictText(item.ai_suggestion.verdict) }} · {{ item.ai_suggestion.model }} · {{ time(item.ai_suggestion.created_at) }}</dd>
                <dt>AI 判断依据</dt><dd>{{ item.ai_suggestion.reason }}</dd>
                <dt>人工确认</dt><dd>{{ item.created_by }} · {{ item.ai_suggestion.edited ? '人工调整后保存' : '与建议一致' }}</dd>
              </dl>
              <dl><dt>参考答案</dt><dd>{{ item.reference_snapshot }}</dd><dt>通过标准</dt><dd>{{ item.criteria_snapshot }}</dd></dl>
            </details>
          </li>
        </ol>
      </template>
    </section>
    <form v-if="mode === 'create' || mode === 'edit'" class="panel case-content" @submit.prevent="save">
      <h2>{{ mode === 'create' ? '新增案例' : '编辑案例' }}</h2>
      <p class="case-meta">请填写已由人工确认的参考答案，保存后状态为“已确认”。失败原因可稍后补充。</p>
      <fieldset :disabled="busy">
        <label>案例标题<input v-model="form.title" :readonly="mode === 'edit'" required maxlength="200" placeholder="例如：退款期限回答错误"/></label>
        <label>输入内容<textarea v-model="form.input" :readonly="mode === 'edit'" required maxlength="10000" rows="4" placeholder="完整记录当时输入的问题或提示词"></textarea></label>
        <label>失败时的实际回答<textarea v-model="form.actual_answer" :readonly="mode === 'edit'" :required="mode === 'create'" maxlength="10000" rows="4" placeholder="原样粘贴当时的错误回答，保留完整内容"></textarea></label>
        <label>失败原因（选填）<textarea v-model="form.failure_reason" maxlength="10000" rows="4" placeholder="尚未查明可以留空，之后再补充"></textarea></label>
        <label>{{ pending ? '请补充或核对参考答案' : '人工确认的参考答案' }}<textarea v-model="form.reference_answer" required maxlength="10000" rows="5" placeholder="填写经过人工核对的正确答案"></textarea></label>
        <label>通过标准（选填）<textarea v-model="form.pass_criteria" maxlength="10000" rows="3" aria-describedby="criteria-help" placeholder="例如：说明签收后 7 天内且商品未使用才可申请退货，不能承诺无条件退货。"></textarea></label>
        <p id="criteria-help" class="case-meta">写明回答必须包含的要点和应避免的错误。人工判断时允许同义表述。</p>
        <div class="button-group"><button class="button primary" type="submit">{{ busy ? '正在保存…' : pending ? '确认参考答案并保存' : '保存案例' }}</button><button class="button" type="button" @click="cancel">取消</button></div>
      </fieldset>
    </form>
  </section>
</template>

<style scoped>
.library-tabs { display: flex; gap: 26px; margin: -8px 0 18px; border-bottom: 1px solid #dfe5ef; }
.library-tabs button { display: flex; align-items: center; gap: 7px; padding: 12px 2px; color: #62718d; font-weight: 550;
  border: 0; background: transparent; border-bottom: 2px solid transparent; }
.library-tabs button[aria-selected="true"] { color: var(--blue); border-color: currentColor; }
@media (max-width: 600px) {
  .library-tabs { gap: 12px; }
  .library-tabs button { font-size: 12px; gap: 4px; }
}
@media (max-width: 365px) { .library-tabs svg { display: none; } }
.case-content { padding: 28px; max-width: 960px; }
.case-content h2, .case-title { overflow-wrap: anywhere; }
.case-content h3 { margin: 24px 0 10px; font-size: 14px; }
.case-meta { overflow-wrap: anywhere; color: #687c9f; font-size: 12px; margin: 14px 0; line-height: 1.8; }
.case-text { white-space: pre-wrap; overflow-wrap: anywhere; padding: 16px; background: #f5f7fc; border-radius: 8px; line-height: 1.8; }
.case-content fieldset { border: 0; padding: 0; margin: 0; min-width: 0; }
.case-content [readonly] { background: #f5f7fc; color: #687c9f; }
.case-title { max-width: 480px; }
.selection { width: 42px; padding-right: 0; }
.selection input { accent-color: #526de9; width: 15px; height: 15px; vertical-align: middle; }
.picked { background: #f3f6ff; }
.blocker { display: block; color: #926720; font-size: 11px; }
.save-notice { color: #28715a; margin: 14px 0; }
.retest-heading, .recent, .retest-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.retest-heading { justify-content: space-between; }
.recent { margin-top: 12px; font-size: 13px; }
form[aria-label="记录复测"] { margin-top: 20px; padding-top: 20px; border-top: 1px solid var(--line); scroll-margin-top: 90px; }
.declaration { margin-top: 16px; padding: 16px; background: #f6f8fd; border-radius: 8px; font-size: 13px; overflow-wrap: anywhere; }
.evidence-fields, .confirm-target { display: flex; align-items: center; gap: 10px; }
.evidence-fields { flex-wrap: wrap; align-items: end; }
.evidence-fields label { min-width: 0; flex: 1 1 220px; }
.evidence-fields input { width: 100%; min-width: 0; }
.confirm-target input { width: 16px; height: 16px; flex-shrink: 0; }
.retest-list li { scroll-margin-top: 90px; }
.retest-list li.evidence { padding: 16px; border-radius: 8px; outline: 2px solid var(--blue); }
legend { padding: 0; font-weight: 600; }
.retest-list { margin: 0; padding: 0; list-style: none; }
.retest-list li { padding: 16px 0 8px; border-top: 1px solid var(--line); overflow-wrap: anywhere; }
.retest-meta, dt { color: #54627d; font-size: 12px; }
.retest-list .pill, .recent .pill { font-size: 12px; white-space: normal; }
dl { display: grid; grid-template-columns: 6em minmax(0, 1fr); gap: 8px 16px; line-height: 1.7; font-size: 13px; margin: 12px 0 4px; }
dd { margin: 0; white-space: pre-wrap; }
details dl { background: #f5f7fc; border-radius: 8px; padding: 16px; margin-top: 4px; }
@media (max-width: 600px) { dl { grid-template-columns: 1fr; gap: 4px; } }
</style>
