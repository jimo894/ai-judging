<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RefreshCw } from 'lucide-vue-next'
import { api, type RecordData } from '../api'
import { agentName, categoryLabel, repairStates, stateColors, type TrackingSummary } from '../modules/failureTracking'

type Row = {
  id: string; title: string; status: string; missing_criteria: boolean; tracking: TrackingSummary
  latest_retest: { verdict: 'PASS' | 'FAIL'; created_at: string } | null; basis_changed: boolean
}
type Page = { items: Row[]; total: number; page_size: number }
const props = defineProps<{ projectId: string; agents: RecordData[]; busy: boolean }>()
const emit = defineEmits<{ open: [id: string]; evidence: [caseId: string, retestId: string] }>()
const time = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
const view = defineModel<{ status: string; page: number }>({ required: true })
const result = ref<Page>()
const pages = computed(() => Math.max(1, Math.ceil((result.value?.total ?? 0) / (result.value?.page_size ?? 10))))
const error = ref(''), reload = ref(0)

watch([view, () => props.projectId, reload], async (_, __, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  error.value = ''
  result.value = undefined
  const params = new URLSearchParams({ project_id: props.projectId, sort: 'repair',
    repair_status: view.value.status, page: String(view.value.page), page_size: '10' })
  try {
    const response: Page = await api('/failure-cases/analytics/cases?' + params)
    if (!current) return
    result.value = response
    if (view.value.page > pages.value) view.value = { ...view.value, page: pages.value }
  } catch (e) { if (current) error.value = (e as Error).message }
}, { immediate: true })
</script>

<template>
  <section class="panel tracking-list" aria-label="修复跟踪">
    <div class="panel-heading">
      <div>
        <h2>修复跟踪 <span class="count">{{ result?.total ?? '…' }} 条</span></h2>
        <p>已重开的案例排在最前，同组按 P0、P1、P2、待定排序。</p>
      </div>
      <div class="button-group">
        <label>修复进度
          <select :value="view.status" @change="view = { status: ($event.target as HTMLSelectElement).value, page: 1 }">
            <option value="">全部进度</option>
            <option v-for="(name, key) in repairStates" :key="key" :value="key">{{ name }}</option>
          </select>
        </label>
        <button class="button secondary" @click="reload++"><RefreshCw :size="14"/>刷新跟踪</button>
      </div>
    </div>
    <p v-if="error" role="alert" class="error-box">{{ error }} <button class="text-button" @click="reload++">重试</button></p>
    <p v-else-if="!result" class="empty-state" role="status">正在加载跟踪记录…</p>
    <div v-else-if="!result.items.length" class="empty-state" role="status">
      <h3>{{ view.status ? '该进度下暂无案例' : '还没有可跟踪的案例' }}</h3>
      <button v-if="view.status" class="text-button" @click="view = { status: '', page: 1 }">查看全部进度</button>
    </div>
    <template v-else>
      <div class="table-wrap">
        <table aria-label="修复跟踪列表">
          <thead><tr><th>案例标题 / 主类型</th><th>修复进度</th><th>优先级</th><th>负责人</th><th>目标 Agent / 版本</th><th>最近复测</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="row in result.items" :key="row.id">
              <td class="title"><strong>{{ row.title }}</strong>
                <small>{{ categoryLabel(row.tracking.category) }}
                  <template v-if="row.status !== 'CONFIRMED'"> · 参考答案待确认</template>
                  <template v-else-if="row.missing_criteria"> · 缺少通过标准</template>
                </small>
                <small v-if="row.tracking.scenario_tags?.length">业务场景 · {{ row.tracking.scenario_tags.join('、') }}</small>
              </td>
              <td class="progress-cell"><span class="pill" :class="stateColors[row.tracking.repair_status]">{{ repairStates[row.tracking.repair_status] }}</span>
                <small v-if="row.tracking.basis_changed">请重新核对依据</small>
                <small v-if="row.tracking.last_tested_at">实测 {{ time(row.tracking.last_tested_at) }}</small>
                <button v-if="row.tracking.verified_retest_id" class="text-button" :disabled="busy"
                  @click="emit('evidence', row.id, row.tracking.verified_retest_id)">查看验证证据</button>
              </td>
              <td class="priority" :class="row.tracking.priority">{{ row.tracking.priority || '待定' }}</td>
              <td class="owner">{{ row.tracking.assignee_id || '未分配' }}</td>
              <td class="target">{{ agentName(agents, row.tracking.target_agent_id) }}
                <small v-if="row.tracking.target_version">{{ row.tracking.target_version }}</small>
              </td>
              <td class="recent">
                {{ !row.latest_retest ? '未复测' : row.latest_retest.verdict === 'PASS' ? '通过' : '失败' }}
                <small v-if="row.basis_changed">依据已变化</small>
                <small v-if="row.latest_retest">提交 {{ time(row.latest_retest.created_at) }}</small>
              </td>
              <td class="operation"><button class="text-button nowrap" :disabled="busy" @click="emit('open', row.id)">查看详情</button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="pages > 1" class="pager">
        <button class="button secondary" :disabled="view.page === 1" @click="view = { ...view, page: view.page - 1 }">上一页</button>
        第 {{ view.page }} / {{ pages }} 页
        <button class="button secondary" :disabled="view.page >= pages" @click="view = { ...view, page: view.page + 1 }">下一页</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.panel-heading, .button-group { flex-wrap: wrap; }
.panel-heading p, small { color: #657694; font-size: 12px; line-height: 1.6; }
label { flex-direction: row; align-items: center; margin: 0; color: #54627d; }
select { width: auto; padding: 9px; }
.table-wrap { container-type: inline-size; }
th, td { padding: 16px; }
td { overflow-wrap: anywhere; max-width: 200px; }
.title { width: 27%; max-width: 350px; }
.title strong { font-size: 13px; }
small { display: block; margin-top: 4px; }
.pill { font-size: 12px; }
.priority { color: #667690; font-weight: 600; }
.P0 { color: #c33b52; }
.P1 { color: #a76b0a; }
.pager { display: flex; align-items: center; justify-content: end; gap: 12px; padding: 16px; font-size: 12px; }
@container (max-width: 810px) {
  table, tbody { display: block; }
  thead { position: absolute; clip-path: inset(50%); width: 1px; height: 1px; overflow: hidden; }
  tbody tr { display: grid; grid-template-columns: 1fr auto; align-items: center; gap: 9px; border-bottom: 1px solid var(--line);
    padding: 16px; grid-template-areas: "title operation" "progress priority" "owner owner" "target target" "recent recent"; }
  td, .title { padding: 0; border: none; max-width: none; min-width: 0; width: auto; }
  .title { grid-area: title; }
  .operation { grid-area: operation; }
  .progress-cell { grid-area: progress; }
  .priority { grid-area: priority; text-align: right; }
  .owner { grid-area: owner; }
  .target { grid-area: target; }
  .recent { grid-area: recent; }
  .owner::before { content: '负责人　'; color: #657694; }
  .target::before { content: '修复目标　'; color: #657694; }
  .recent::before { content: '最近复测　'; color: #657694; }
  .target small, .recent small { display: inline; margin-left: 8px; }
}
</style>
