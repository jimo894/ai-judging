<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ClipboardList, RefreshCw } from 'lucide-vue-next'
import { api, ApiError, type RecordData } from '../api'
import { agentSource } from '../modules/agentSources'
import { actions, agentName, categories, priorities, repairStates, stateColors, eventNames, categoryLabel, scenarioTags,
  type Action, type TrackingDetail, type VerificationTarget } from '../modules/failureTracking'

const props = defineProps<{
  projectId: string; caseId: string; agents: RecordData[]; busy: boolean; prerequisite: string; canVerify: boolean
}>()
const emit = defineEmits<{ verify: [target: VerificationTarget]; evidence: [id: string] }>()
let initialLoad: Promise<void>
defineExpose({ refresh, ready: () => initialLoad })
const saving = defineModel<boolean>('saving', { required: true })
const base = '/failure-cases/' + encodeURIComponent(props.caseId) + '/tracking'
const query = '?project_id=' + encodeURIComponent(props.projectId)
const data = ref<TrackingDetail>()
const state = computed(() => data.value?.tracking)
const loading = ref(false), error = ref(''), notice = ref(''), conflict = ref(false)
const editing = ref<Action | null>(null)
const draft = ref({ owner: '', priority: '', category: '', tags: '', agent: '', version: '', note: '', reason: '' })
const disabled = computed(() => props.busy || saving.value || loading.value)
const allowed = (action: Action) => data.value?.allowed_actions.includes(action)
const resubmit = computed(() => state.value?.repair_status === 'PENDING_VERIFICATION')
const target = computed(() => {
  const t = state.value
  if (!t?.round_id || !t.target_agent_id || !t.target_version || !(resubmit.value || t.repair_status === 'VERIFIED')) return
  return { round_id: t.round_id, target_agent_id: t.target_agent_id, target_version: t.target_version }
})
const selectedAgent = computed(() => props.agents.find(a => a.id === draft.value.agent))
const fields: Record<string, string> = {
  assignee_id: '负责人', priority: '优先级', category: '主类型', repair_status: '修复进度',
  fix_note: '修复说明', target_agent_id: '目标 Agent', target_version: '目标版本',
  round_id: '验证轮次', last_tested_at: '实际测试时间', scenario_tags: '业务场景',
}
const confirmLabels = {
  ASSIGN: '保存分派', SET_PRIORITY: '保存优先级', CLASSIFY: '保存分类',
  START: '确认开始', SUBMIT_FIX: '确认提交修复', REOPEN: '确认重开',
}
const label = (action: Action) => action === 'SUBMIT_FIX' && resubmit.value ? '重新提交修复' : actions[action]
const time = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
function display(field: string, value: string | string[] | null) {
  if (Array.isArray(value)) return value.join('、') || '无'
  if (field === 'last_tested_at') return value ? time(value) : '无'
  if (field === 'assignee_id') return value || '未分配'
  if (field === 'priority') return value || '待定'
  if (field === 'category') return categoryLabel(value)
  if (field === 'repair_status') return repairStates[value as keyof typeof repairStates]
  if (field === 'target_agent_id') {
    const name = agentName(props.agents, value)
    return value && value !== name ? name + ' (' + value + ')' : name
  }
  return value || '无'
}
const submitBlocker = computed(() => props.prerequisite ||
  (!state.value?.assignee_id || !data.value?.assignees.includes(state.value.assignee_id) ? '请先分派当前项目的负责人。' : '') ||
  (!props.agents.length ? '请先在当前项目配置目标 Agent。' : ''))

async function refresh() {
  loading.value = true
  error.value = notice.value = ''
  try {
    data.value = await api(base + query)
    conflict.value = false
    if (editing.value) notice.value = '已加载最新进度，保留了你的填写。请核对变化后再决定是否提交。'
  } catch (e) { error.value = (e as Error).message }
  finally { loading.value = false }
}
function cancel() {
  editing.value = null
  error.value = notice.value = ''
}
function begin(action: Action) {
  const current = state.value!
  error.value = notice.value = ''
  editing.value = action
  draft.value = { owner: current.assignee_id || '', priority: current.priority || '', category: categoryLabel(current.category) === '未分类' ? '' : current.category!,
    tags: current.scenario_tags?.join('，') || '',
    agent: current.target_agent_id || '', version: current.target_version || '', note: current.fix_note || '', reason: '' }
  if (action === 'START' && current.assignee_id && data.value?.assignees.includes(current.assignee_id)) void submit()
}
function payload(action: Action) {
  const d = draft.value
  switch (action) {
    case 'ASSIGN': case 'START': return { assignee_id: d.owner || null }
    case 'SET_PRIORITY': return { priority: d.priority || null }
    case 'CLASSIFY': return { category: d.category || null, scenario_tags: scenarioTags(d.tags) }
    case 'SUBMIT_FIX': return { fix_note: d.note, target_agent_id: d.agent, target_version: d.version }
    case 'REOPEN': return { reason: d.reason }
  }
}
async function submit() {
  const action = editing.value
  if (!action || !state.value || disabled.value || conflict.value || !allowed(action)) return
  saving.value = true
  error.value = notice.value = ''
  try {
    data.value = await api(base + '/actions' + query, 'POST', {
      action, revision: state.value.revision, ...payload(action),
    })
    editing.value = null
    notice.value = action === 'SUBMIT_FIX' ? '修复已提交，等待验证。' : '跟踪记录已更新。'
  } catch (e) {
    conflict.value = e instanceof ApiError && e.code === 'TRACKING_CONFLICT'
    error.value = (e as Error).message
  } finally { saving.value = false }
}
onMounted(() => { initialLoad = refresh() })
</script>

<template>
  <section class="panel tracking" aria-label="修复跟踪" :aria-busy="loading || saving">
    <div class="bar">
      <h2><ClipboardList :size="18"/>修复跟踪</h2>
      <span v-if="state" class="pill" :class="stateColors[state.repair_status]">{{ repairStates[state.repair_status] }}</span>
      <button v-if="!editing" class="text-button refresh" :disabled="disabled" @click="refresh"><RefreshCw :size="14"/>刷新进度</button>
    </div>
    <p v-if="loading" role="status" class="hint">正在加载进度…</p>
    <template v-if="state && data">
      <dl class="metadata">
        <div><dt>负责人</dt><dd>{{ display('assignee_id', state.assignee_id) }}</dd></div>
        <div><dt>优先级</dt><dd :class="state.priority">{{ display('priority', state.priority) }}</dd></div>
        <div><dt>主类型</dt><dd>{{ display('category', state.category) }}</dd></div>
        <div v-if="state.scenario_tags?.length" class="scenarios"><dt>业务场景标签</dt><dd>{{ state.scenario_tags.join('、') }}</dd></div>
      </dl>
      <div v-if="state.round_id" class="plan">
        <h3>{{ state.repair_status === 'REOPENED' || state.repair_status === 'IN_PROGRESS' ? '上次提交' : '修复目标' }}</h3>
        <p>{{ agentName(agents, state.target_agent_id) }} · 目标版本 {{ state.target_version }}</p>
        <p class="note">{{ state.fix_note }}</p>
        <small>验证轮次 {{ state.round_id }}</small>
        <p v-if="state.basis_changed" class="hint">参考答案或通过标准已变化，旧验证已失效。请重新核对本轮依据。</p>
        <p v-if="state.last_tested_at">实际测试时间 {{ time(state.last_tested_at) }}
          <button v-if="state.last_retest_id" class="text-button" @click="emit('evidence', state.last_retest_id)">查看验证证据</button>
        </p>
        <p v-if="target" class="hint">{{ resubmit ? '普通复测只保留历史，不会自动将本轮标为已验证。' : '再次验证同一目标时，人工判定失败会重开案例。' }}</p>
        <button v-if="target && canVerify" class="button primary verify" :disabled="disabled || conflict || !!prerequisite || !!editing"
          @click="emit('verify', target)">验证本次修复</button>
      </div>
      <div v-if="!editing && data.allowed_actions.length" class="buttons">
        <button v-for="action in data.allowed_actions" :key="action" class="button"
          :class="action === 'START' || action === 'SUBMIT_FIX' ? 'primary' : 'secondary'"
          :disabled="disabled || conflict || (action === 'SUBMIT_FIX' && !!submitBlocker)" @click="begin(action)">
          {{ label(action) }}
        </button>
      </div>
      <p v-if="allowed('SUBMIT_FIX') && submitBlocker" class="hint">{{ submitBlocker }}</p>
      <form v-if="editing" :aria-label="label(editing)" @submit.prevent="submit">
        <fieldset :disabled="disabled">
          <legend>{{ label(editing) }}</legend>
          <label v-if="editing === 'ASSIGN' || editing === 'START'">负责人
            <select v-model="draft.owner" :required="editing === 'START'">
              <option value="" :disabled="editing === 'START'">{{ editing === 'START' ? '请选择负责人' : '未分配' }}</option>
              <option v-for="name in data.assignees" :key="name" :value="name">{{ name }}</option>
            </select>
          </label>
          <label v-else-if="editing === 'SET_PRIORITY'">优先级
            <select v-model="draft.priority"><option value="">待定</option>
              <option v-for="(title, key) in priorities" :key="key" :value="key">{{ key }} · {{ title }}</option>
            </select>
          </label>
          <template v-else-if="editing === 'CLASSIFY'">
            <label>主类型
              <select v-model="draft.category"><option value="">未分类</option>
                <option v-for="(title, key) in categories" :key="key" :value="key">{{ title }}</option>
              </select>
            </label>
            <label>业务场景标签<input v-model="draft.tags" placeholder="如退款、售后，用逗号分隔"></label>
            <p class="hint">最多 8 个标签，每个最多 32 字。仅主类型计入排行。</p>
          </template>
          <template v-else-if="editing === 'SUBMIT_FIX'">
            <p v-if="resubmit" class="hint">修改方案或目标后提交，将开启新一轮验证。旧方案保留在时间线中。</p>
            <div class="target">
              <label>目标 Agent<select v-model="draft.agent" required>
                <option disabled value="">请选择当前项目的 Agent</option>
                <option v-for="agent in agents" :key="agent.id" :value="agent.id">{{ agent.name }} · {{ agent.id }} · {{agentSource(agent.adapter)}} · v{{agent.version}}</option>
              </select></label>
              <label>目标版本<input v-model="draft.version" required maxlength="200" placeholder="填写可核对的版本标识"></label>
            </div>
            <p v-if="selectedAgent" class="hint">{{ selectedAgent.adapter === 'MOCK' ? '此模拟 Agent 自动返回的版本为 ' + selectedAgent.variant + '。' : ['LOCAL_QWEN','OPENAI'].includes(selectedAgent.adapter) ? '模型服务需明确报告部署版本，模型别名和配置摘要无法验证修复。' : selectedAgent.adapter==='HTTP' ? '自动验证需服务返回 agent_version 或 model_version。' : '外部应用未报告部署版本时需人工核实。' }}实际版本须与目标版本完全一致。</p>
            <label>修复说明<textarea v-model="draft.note" required maxlength="10000" rows="3" placeholder="说明修改了什么，以及需要复验的行为"></textarea></label>
          </template>
          <label v-else-if="editing === 'REOPEN'">重开理由<textarea v-model="draft.reason" required rows="3" maxlength="2000"></textarea></label>
          <p v-if="!allowed(editing)" class="hint">当前进度或权限已变化，无法继续此操作。请先保留所填内容。</p>
          <div class="buttons">
            <button class="button primary" type="submit" :disabled="conflict || !allowed(editing) || (editing === 'SUBMIT_FIX' && !!submitBlocker)">
              {{ saving ? '正在保存…' : confirmLabels[editing] }}
            </button>
            <button class="button secondary" type="button" @click="cancel">取消</button>
          </div>
        </fieldset>
      </form>
    </template>
    <p v-if="error || conflict" class="error-box" role="alert">
      {{ error || '当前进度已变化，请刷新后继续。' }}
      <button v-if="conflict" class="text-button" :disabled="disabled" @click="refresh">{{ editing ? '加载最新进度并保留填写' : '加载最新进度' }}</button>
    </p>
    <p v-if="notice" role="status" class="notice">{{ notice }}</p>
    <div v-if="data" class="history">
      <h3>跟踪时间线 <span class="count">{{ data.events.length }}</span></h3>
      <p v-if="!data.events.length" class="hint">暂无跟踪操作</p>
      <ol v-else aria-label="跟踪时间线">
        <li v-for="event in data.events" :key="event.id">
          <div class="bar"><strong>{{ eventNames[event.action] }}</strong><span>{{ event.actor }}</span>
            <time :datetime="event.created_at">{{ time(event.created_at) }}</time></div>
          <template v-for="(value, key) in event.after" :key="key">
            <div v-if="fields[key]" class="delta-row"><span>{{ fields[key] }}</span>
              <span class="note">{{ display(key, event.before[key]) }} → {{ display(key, value) }}</span>
            </div>
          </template>
          <div v-if="event.reason" class="delta-row"><span>{{ event.action === 'REOPEN' ? '重开理由' : '变更原因' }}</span><span class="note">{{ event.reason }}</span></div>
          <button v-if="event.retest_id" class="text-button" @click="emit('evidence', event.retest_id)">查看关联复测</button>
        </li>
      </ol>
    </div>
  </section>
</template>

<style scoped>
.tracking { padding: 24px 28px; max-width: 960px; font-size: 13px; overflow-wrap: anywhere; }
.bar, .buttons, h2, .refresh { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
h2 svg { color: var(--blue); }
.refresh { margin-left: auto; gap: 6px; }
.pill { font-size: 12px; }
.metadata { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 16px; margin: 20px 0 0; }
.metadata div { border-left: 2px solid #dee6fa; padding-left: 12px; }
.scenarios { grid-column: 1 / -1; }
dt, .hint, small, time, .delta-row span:first-child { color: #677995; font-size: 12px; }
dd { margin: 7px 0 0; font-weight: 600; }
.P0 { color: #c33b52; }
.P1 { color: #a76b0a; }
.buttons, .plan, form, .history { margin-top: 18px; }
.plan, form { background: #f6f8fd; padding: 16px 18px; border-radius: 8px; }
.plan p, .hint, .notice { line-height: 1.7; margin-top: 8px; }
.plan small { display: block; margin-top: 10px; }
.verify { margin-top: 12px; }
.note { white-space: pre-wrap; }
.notice { color: #247356; }
fieldset { min-width: 0; border: 0; padding: 0; margin: 0; }
legend { padding: 0; font-weight: 600; }
label { margin: 12px 0 0; min-width: 0; }
.target { display: grid; grid-template-columns: 1fr 1fr; gap: 0 15px; }
.history { border-top: 1px solid var(--line); padding-top: 18px; }
.count { margin-left: 5px; }
ol { padding: 0 0 0 6px; list-style: none; margin: 18px 0 0; max-height: 460px; overflow: auto; }
li { padding: 0 8px 16px 18px; position: relative; border-left: 1px solid #d8e1fa; }
li:last-child { padding-bottom: 0; }
li::before { content: ''; width: 8px; height: 8px; position: absolute; left: -5px; top: 5px; border-radius: 50%; background: #8497ed; }
li .bar { font-size: 12px; color: #627292; margin-bottom: 6px; }
li strong { color: #23304a; font-size: 13px; }
.delta-row { display: grid; grid-template-columns: 7em minmax(0, 1fr); line-height: 1.8; font-size: 12px; }
@media (max-width: 600px) {
  .tracking { padding: 16px; }
  .metadata { gap: 6px; }
  .metadata div { padding-left: 6px; }
  .target, .delta-row { grid-template-columns: minmax(0, 1fr); }
  .buttons .button { padding: 10px; }
}
</style>
