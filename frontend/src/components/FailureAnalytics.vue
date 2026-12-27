<script setup lang="ts">
import { computed, nextTick, ref, shallowRef, watch } from 'vue'
import { CircleCheck, CircleX, ClipboardList, Clock3, FileQuestion, History, Layers3, RefreshCw, RotateCcw, UserRoundSearch, BadgeCheck, ListChecks } from 'lucide-vue-next'
import { api } from '../api'
import { metrics, newAnalyticsView, type AnalyticsView, type Metric } from '../modules/failureAnalytics'
import { repairStates, stateColors, priorities, categoryLabel, type TrackingSummary } from '../modules/failureTracking'

const props = defineProps<{ projectId: string; busy: boolean }>()
const emit = defineEmits<{ open: [id: string]; evidence: [caseId: string, retestId: string] }>()
const view = defineModel<AnalyticsView>({ required: true })
const sources = { MANUAL: '手动录入', EVALUATION_IMPORT: '评测结果导入', UNKNOWN: '未记录' }
const icons = {
  TOTAL: Layers3, PENDING_CONFIRMATION: Clock3, MISSING_CRITERIA: FileQuestion, UNTESTED: ClipboardList,
  BASIS_CHANGED: History, LATEST_PASS: CircleCheck, LATEST_FAIL: CircleX,
  PENDING_VERIFICATION: ListChecks, VERIFIED: BadgeCheck, REOPENED: RotateCcw, UNASSIGNED: UserRoundSearch,
}
type Summary = {
  assignees: string[]
  category_ranking: { category: string; total: number; unresolved: number }[]
  counts: Record<Metric, number>
  verified_ratio: number | null
  trend: { date: string; count: number; verified: number; reopened: number }[]
  sources: Partial<Record<keyof typeof sources, number>>
}
type CaseRow = {
  tracking: TrackingSummary
  id: string; title: string; created_at: string; source_type: keyof typeof sources
  status: string; missing_criteria: boolean; basis_changed: boolean
  latest_retest: { verdict: 'PASS' | 'FAIL'; created_at: string; created_by: string } | null
}
type Page = { items: CaseRow[]; total: number; page_size: number; page: number }
const clock = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
})
const time = (instant: string) => clock.format(new Date(instant))
const shortDay = (date: string) => date.slice(5).replace('-', '/')
const refresh = ref(0)
const details = ref<HTMLElement>()
const invalidDates = computed(() => !!view.value.date_to && view.value.date_from > view.value.date_to)
const query = computed(() => {
  const { date_from, date_to, source_type, status, priority, assignee_id } = view.value
  const params = new URLSearchParams({ project_id: props.projectId })
  for (const [key, value] of Object.entries({ date_from, date_to, source_type, status, priority, assignee_id })) {
    if (value) params.set(key, value)
  }
  return params.toString()
})

// A card or page change only reloads the rows. Discard stale responses after a filter or project change.
function useAnalytics<T>(path: () => string) {
  const data = shallowRef<T>()
  const error = ref('')
  watch([path, refresh], async ([url], _, onCleanup) => {
    let current = true
    onCleanup(() => { current = false })
    data.value = undefined
    error.value = ''
    if (invalidDates.value) return
    try {
      const result = await api('/failure-cases/analytics' + url)
      if (current) data.value = result
    } catch (e) {
      if (current) error.value = (e as Error).message
    }
  }, { immediate: true })
  return { data, error }
}
const { data: summary, error: summaryError } = useAnalytics<Summary>(() => '?' + query.value + '&days=' + view.value.days)
const owners = ref<string[]>([])
watch(summary, value => { if (value) owners.value = value.assignees })
const ranking = computed(() => summary.value?.category_ranking.filter(group => group.category !== 'UNCLASSIFIED' && group.total) || [])
const unclassified = computed(() => summary.value?.category_ranking.find(group => group.category === 'UNCLASSIFIED'))
const rankRows = computed(() => unclassified.value ? [...ranking.value, unclassified.value] : ranking.value)
const rankColumns = ['total', 'unresolved'] as const
const listLabel = computed(() => view.value.category
  ? categoryLabel(view.value.category) + (view.value.unresolved ? ' · 尚未验证' : '')
  : view.value.metric === 'TOTAL' ? '全部案例' : metrics[view.value.metric])
const { data: rows, error: rowsError } = useAnalytics<Page>(() =>
  '/cases?' + query.value + '&metric=' + view.value.metric + '&page=' + view.value.page + '&page_size=10'
  + (view.value.category ? '&category=' + encodeURIComponent(view.value.category) : '') + (view.value.unresolved ? '&unresolved=true' : ''))
const pages = computed(() => rows.value ? Math.max(1, Math.ceil(rows.value.total / rows.value.page_size)) : 1)
watch(rows, result => {
  if (result && result.page > pages.value) update({ page: pages.value })
})
const seriesNames = { count: '新增案例', verified: '验证通过', reopened: '重开' }
const trend = computed(() => summary.value?.trend.map(day => ({ date: day.date, value: day[view.value.series] })) || [])
const peak = computed(() => Math.max(0, ...trend.value.map(day => day.value)))
function sumSeries(key: AnalyticsView['series']) {
  return summary.value?.trend.reduce((sum, day) => sum + day[key], 0) ?? 0
}
function dayLabel(date: string, value: number) {
  return date + ' ' + (view.value.series === 'count' ? '新增 ' + value + ' 条' : seriesNames[view.value.series] + ' ' + value + ' 次')
}
const total = computed(() => summary.value?.counts.TOTAL ?? 0)
function update(fields: Partial<AnalyticsView>) {
  view.value = { ...view.value, ...fields }
}
async function showMetric(metric: Metric, category = '', unresolved = false) {
  update({ metric, page: 1, category, unresolved })
  await nextTick()
  const panel = details.value
  if (panel && panel.getBoundingClientRect().top + 180 > window.innerHeight) panel.scrollIntoView()
}
function filter(fields: Partial<AnalyticsView>) {
  update({ ...fields, metric: 'TOTAL', category: '', unresolved: false, page: 1 })
}
function inputValue(event: Event) {
  return (event.target as HTMLInputElement | HTMLSelectElement).value
}
</script>

<template>
  <section class="analytics" aria-label="分析看板">
    <div class="filters panel">
      <label>创建开始日期<input type="date" :value="view.date_from" @change="filter({ date_from: inputValue($event) })"></label>
      <label>创建结束日期<input type="date" :value="view.date_to" @change="filter({ date_to: inputValue($event) })"></label>
      <label>案例来源<select :value="view.source_type" @change="filter({ source_type: inputValue($event) })">
        <option value="">全部来源</option>
        <option v-for="(name, key) in sources" :key="key" :value="key">{{ name }}</option>
      </select></label>
      <label>确认状态<select :value="view.status" @change="filter({ status: inputValue($event) })">
        <option value="">全部状态</option><option value="PENDING_CONFIRMATION">待确认</option><option value="CONFIRMED">已确认</option>
      </select></label>
      <label>优先级<select :value="view.priority" @change="filter({ priority: inputValue($event) })">
        <option value="">全部优先级</option>
        <option v-for="(label, key) in priorities" :key="key" :value="key" :title="label">{{ key }}</option>
        <option value="UNSET">待定</option>
      </select></label>
      <label>负责人<select :value="view.assignee_id" @change="filter({ assignee_id: inputValue($event) })">
        <option value="">全部负责人</option><option value="@unassigned">未分配</option>
        <option v-for="owner in owners" :key="owner" :value="owner">{{ owner }}</option>
      </select></label>
      <div class="button-group">
        <button class="button secondary" @click="view = newAnalyticsView()"><RotateCcw :size="14"/>重置筛选</button>
        <button class="button primary" :disabled="invalidDates" @click="refresh++"><RefreshCw :size="14"/>刷新看板</button>
      </div>
    </div>
    <p class="scope">北京时间（UTC+8） · 创建日期含首尾两天。最近复测取最后提交的人工判定，只有参考答案和通过标准仍匹配时才计入通过或失败。</p>
    <p v-if="invalidDates" role="alert" class="error-box">创建开始日期不能晚于结束日期。</p>
    <p v-else-if="summaryError" role="alert" class="error-box">看板加载失败，{{ summaryError }}
      <button class="text-button" @click="refresh++">重试</button>
    </p>
    <p v-else-if="!summary" role="status" class="panel empty-state">正在统计案例…</p>
    <template v-else>
      <div class="metrics" role="group" aria-label="按指标查看案例">
        <button v-for="(label, key) in metrics" :key="key" class="metric" :class="key"
          :aria-pressed="view.metric === key && !view.category" aria-controls="analytics-cases" @click="showMetric(key)">
          <span>{{ label }}</span>
          <strong>{{ summary.counts[key] }}</strong>
          <component :is="icons[key]" :size="18" aria-hidden="true"/>
        </button>
        <div class="metric ratio">
          <span>已验证占比</span>
          <strong>{{ summary.verified_ratio == null ? '—' : (summary.verified_ratio * 100).toFixed(1) + '%' }}</strong>
          <span class="scope">当前已验证 {{ summary.counts.VERIFIED }} 条 / 筛选案例 {{ total }} 条</span>
        </div>
      </div>
      <div class="charts">
        <section class="panel" aria-label="新增案例趋势与修复事件">
          <div class="panel-heading">
            <h2>案例与修复趋势</h2>
            <div class="period">
              <button v-for="days in [7, 30]" :key="days" :aria-pressed="view.days === days"
                @click="update({ days })">近 {{ days }} 天</button>
            </div>
          </div>
          <div class="series" role="group" aria-label="趋势类型">
            <button v-for="(title, key) in seriesNames" :key="key" :class="key" :aria-pressed="view.series === key"
              @click="update({series: key})">{{ title }} {{ sumSeries(key) }} {{ key === 'count' ? '条' : '次' }}</button>
          </div>
          <div v-if="peak" class="trend-scroll">
            <div class="trend" :class="[view.series, { month: view.days === 30 }]">
              <component :is="view.series === 'count' ? 'button' : 'div'" v-for="(day, index) in trend" :key="day.date"
                :title="dayLabel(day.date, day.value)" :aria-label="dayLabel(day.date, day.value)"
                @click="view.series === 'count' && filter({ date_from: day.date, date_to: day.date })">
                <span class="column">
                  <b v-if="view.days === 7 || day.value">{{ day.value }}</b>
                  <i :style="{ height: (day.value / peak * 80) + '%' }"></i>
                </span>
                <span class="tick">{{ view.days === 7 || index % 5 === 0 || index === 29 ? shortDay(day.date) : '' }}</span>
              </component>
            </div>
          </div>
          <p v-else class="no-trend">筛选范围内近 {{ view.days }} 天没有{{ seriesNames[view.series] }}记录</p>
          <p class="scope trend-note">按发生日统计，验证通过和重开按次数累计，同一案例可计多次。</p>
        </section>
        <section class="panel" aria-label="来源分布">
          <div class="panel-heading"><h2>来源分布</h2><span class="scope">占筛选案例总数</span></div>
          <div class="sources">
            <button v-for="(count, key) in summary.sources" :key="key" :class="key"
              @click="filter({ source_type: key })" :title="'筛选来源为“' + sources[key] + '”的案例'">
              <span>{{ sources[key] }}</span><strong>{{ count }} 条</strong>
              <span>{{ total ? ((count ?? 0) / total * 100).toFixed(1) + '%' : '—' }}</span>
              <span class="track"><i :style="{ width: (total ? (count ?? 0) / total * 100 : 0) + '%' }"></i></span>
            </button>
          </div>
        </section>
      </div>
      <section class="panel ranking" aria-label="失败类型排行">
        <div class="panel-heading">
          <h2>失败类型排行</h2>
          <span class="scope">每案仅计一个主类型 · 尚未验证含已重开</span>
        </div>
        <div class="rank-body">
          <div class="rank-row scope"><span>主类型</span><span>案例数</span><span>尚未验证</span></div>
          <p v-if="!ranking.length" class="scope">{{ total ? '暂无已确认类型。点击未分类数量，从案例详情补标。' : '暂无可统计的案例。' }}</p>
          <div v-for="(group, i) in rankRows" :key="group.category"
            class="rank-row" :class="{ unknown: group.category === 'UNCLASSIFIED' }">
            <div class="rank-label">
              <span v-if="group.category !== 'UNCLASSIFIED'" class="index">{{ i + 1 }}</span>
              <span>{{ categoryLabel(group.category) }}</span>
              <span class="track" v-if="group.category !== 'UNCLASSIFIED'" aria-hidden="true">
                <i :style="{width: (group.total / ranking[0].total * 100) + '%'}"></i>
              </span>
            </div>
            <button v-for="key in rankColumns" :key="key" :disabled="!group[key]"
              :class="key" :aria-label="categoryLabel(group.category) + (key === 'total' ? ' 共 ' : ' 尚未验证 ') + group[key] + ' 条'"
              :aria-pressed="view.category === group.category && view.unresolved === (key === 'unresolved')" aria-controls="analytics-cases"
              @click="showMetric('TOTAL', group.category, key === 'unresolved')">{{ group[key] }}</button>
          </div>
        </div>
      </section>
      <section id="analytics-cases" ref="details" class="panel" aria-label="案例明细">
        <div class="panel-heading">
          <h2 aria-live="polite">案例明细 <span class="count">{{ listLabel }} · {{ rows?.total ?? '…' }} 条</span></h2>
          <button v-if="view.metric !== 'TOTAL' || view.category" class="text-button" @click="showMetric('TOTAL')">查看全部案例</button>
        </div>
        <p v-if="rowsError" class="error-box" role="alert">明细加载失败，{{ rowsError }}
          <button class="text-button" @click="refresh++">重试</button>
        </p>
        <p v-else-if="!rows" role="status" class="empty-state">正在加载案例…</p>
        <div v-else-if="!rows.items.length" role="status" class="empty-state">
          <h3>{{ total ? '该指标下暂无案例' : '当前筛选范围内暂无案例' }}</h3>
          <button class="text-button" @click="view = newAnalyticsView()">重置并查看全部案例</button>
        </div>
        <template v-else>
          <div class="table-wrap">
            <table aria-label="看板案例明细">
              <thead><tr><th>案例标题</th><th>创建时间</th><th>来源</th><th>参考答案</th><th>最近复测</th><th>修复进度</th><th>操作</th></tr></thead>
              <tbody>
                <tr v-for="row in rows.items" :key="row.id">
                  <td class="title">{{ row.title }}
                    <small>{{ categoryLabel(row.tracking.category) }} · {{ row.tracking.priority || '待定' }}</small>
                    <small class="tags" v-if="row.tracking.scenario_tags?.length">业务场景 · {{ row.tracking.scenario_tags.join('、') }}</small>
                  </td>
                  <td class="created nowrap">{{ time(row.created_at) }}</td>
                  <td class="source">{{ sources[row.source_type] }}</td>
                  <td class="reference">
                    <span class="pill" :class="row.status === 'CONFIRMED' ? 'success' : 'warning'">{{ row.status === 'CONFIRMED' ? '已确认' : '待确认' }}</span>
                    <small v-if="row.missing_criteria">缺少通过标准</small>
                  </td>
                  <td class="latest">
                    <template v-if="row.latest_retest">
                      <span v-if="row.basis_changed" class="pill warning">依据已变化</span>
                      <span v-else class="pill" :class="row.latest_retest.verdict === 'PASS' ? 'success' : 'danger'">
                        {{ row.latest_retest.verdict === 'PASS' ? '通过' : '失败' }}
                      </span>
                      <small><template v-if="row.basis_changed">原判{{ row.latest_retest.verdict === 'PASS' ? '通过' : '失败' }} · </template>{{ time(row.latest_retest.created_at) }} · {{ row.latest_retest.created_by }}</small>
                    </template>
                    <span v-else class="scope">未复测</span>
                  </td>
                  <td class="repair">
                    <span class="pill" :class="stateColors[row.tracking.repair_status]">{{ repairStates[row.tracking.repair_status] }}</span>
                    <small>{{ row.tracking.assignee_id || '未分配' }}</small>
                    <small v-if="row.tracking.last_tested_at">实测 {{ time(row.tracking.last_tested_at) }}</small>
                    <button v-if="row.tracking.verified_retest_id" class="text-button" :disabled="busy"
                      @click="emit('evidence', row.id, row.tracking.verified_retest_id)">查看验证证据</button>
                  </td>
                  <td class="action"><button class="text-button nowrap" :disabled="busy" @click="emit('open', row.id)">查看详情</button></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div v-if="pages > 1" class="pager">
            <button class="button secondary" :disabled="view.page === 1" @click="update({ page: view.page - 1 })">上一页</button>
            <span>第 {{ view.page }} / {{ pages }} 页</span>
            <button class="button secondary" :disabled="view.page === pages" @click="update({ page: view.page + 1 })">下一页</button>
          </div>
        </template>
      </section>
    </template>
  </section>
</template>

<style scoped>
.analytics { --ink: #52627c; --soft: #687995; }
.analytics .panel { margin-bottom: 0; }
.filters { display: flex; align-items: end; flex-wrap: wrap; gap: 14px; padding: 16px 20px; }
.filters label { margin: 0; flex: 1 1 106px; color: var(--ink); min-width: 0; }
.filters label:nth-child(-n+2) { flex-basis: 143px; }
.filters .button-group { margin-left: auto; }
.filters input, .filters select { height: 37px; padding: 7px 10px; }
.filters .button { height: 37px; padding: 0 13px; }
.scope { color: var(--soft); font-size: 12px; line-height: 1.75; }
p.scope { margin: 10px 0 16px; }
.metrics { display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)); gap: 12px; }
.metric { --accent: #526de9; position: relative; border: 1px solid var(--line); border-radius: 10px;
  padding: 16px; background: white; text-align: left; font-size: 13px; color: var(--ink); }
.metric strong { display: block; margin-top: 11px; font-size: 28px; line-height: 1.1; color: #243552; font-weight: 620; }
.metric svg { position: absolute; right: 16px; bottom: 19px; color: var(--accent); }
button.metric:hover { border-color: var(--accent); }
.ratio { grid-column: span 3; display: grid; grid-template-columns: auto 1fr; align-items: center; gap: 4px 18px; }
.ratio span:first-child { grid-column: 1 / -1; }
.ratio strong { margin: 0; color: #178363; }
.metric[aria-pressed=true] { border-color: var(--accent); box-shadow: inset 0 0 0 1px var(--accent); color: var(--accent); }
.metric[aria-pressed=true] strong { color: inherit; }
.metric.TOTAL[aria-pressed=true] { background: var(--accent); color: white; }
.metric.TOTAL[aria-pressed=true] svg { color: white; }
.PENDING_CONFIRMATION, .MISSING_CRITERIA { --accent: #ad6b18; }
.BASIS_CHANGED { --accent: #8261c7; }
.LATEST_PASS, .VERIFIED, .verified { --accent: #178363; }
.LATEST_FAIL, .REOPENED, .reopened { --accent: #cd475b; }
.UNASSIGNED, .PENDING_VERIFICATION { --accent: #ad6b18; }
.series { display: flex; flex-wrap: wrap; gap: 6px; margin: 12px 16px 0; }
.series button { padding: 5px 8px; color: var(--ink); border: 1px solid transparent; border-radius: 6px; background: #f6f8fc; font-size: 12px; }
.series button[aria-pressed=true] { border-color: currentColor; color: var(--accent, #425bd1); background: white; }
p.trend-note { margin: 0 20px 12px; }
.charts { display: grid; grid-template-columns: minmax(0, 1.8fr) minmax(280px, 1fr); gap: 18px; margin: 18px 0; }
.analytics .panel-heading { min-height: 59px; padding: 13px 20px; }
.analytics .count { color: var(--soft); font-size: 12px; font-weight: 400; }
.period { display: flex; padding: 3px; border-radius: 7px; background: #f1f4fa; }
.period button { border: 0; padding: 5px 10px; border-radius: 5px; color: var(--ink); font-size: 12px; background: transparent; }
.period button[aria-pressed=true] { color: #425bd1; background: white; box-shadow: 0 1px 4px #1a38721a; }
.trend-scroll { overflow-x: auto; padding: 15px 20px 16px; direction: rtl; }
.trend { display: flex; min-width: 280px; direction: ltr; }
.trend.month { min-width: 620px; padding: 0 10px; }
.trend > * { display: flex; flex-direction: column; align-items: stretch; flex: 1; min-width: 0;
  border: 0; padding: 0; color: var(--soft); font-size: 11px; background: none; }
.column { display: flex; flex-direction: column; align-items: center; justify-content: end; height: 115px;
  border-bottom: 1px solid #dfe5ef; background: repeating-linear-gradient(to top, transparent 0 37px, #f1f4fa 37px 38px); }
.column b { margin-bottom: 4px; color: var(--ink); font-weight: 550; }
.column i { width: 42%; max-width: 38px; border-radius: 5px 5px 0 0; background: var(--accent, #7086ed); }
.month i { width: 68%; border-radius: 3px 3px 0 0; }
.trend button:hover i, .trend button:focus-visible i { background: #415cda; }
.trend button:hover { color: var(--blue); background: #f6f8ff; }
.tick { margin-top: 9px; align-self: center; white-space: nowrap; }
.no-trend, .sources { min-height: 170px; display: flex; justify-content: center; }
.no-trend { align-items: center; color: var(--soft); font-size: 12px; }
.sources { flex-direction: column; gap: 18px; padding: 16px 20px; }
.sources button { display: grid; grid-template-columns: 1fr auto 56px; gap: 9px; font-size: 12px; padding: 0;
  border: 0; background: white; text-align: right; color: var(--soft); }
.sources button span:first-child { text-align: left; color: var(--ink); }
.sources button:hover span:first-child { color: var(--blue); text-decoration: underline; }
.sources strong { color: #263854; }
.track { grid-column: 1 / -1; height: 7px; border-radius: 5px; overflow: hidden; background: #eff2f9; }
.track i { display: block; height: 100%; border-radius: inherit; background: #7086ed; }
.EVALUATION_IMPORT i { background: #42b79c; }
.UNKNOWN i { background: #9daac4; }
.analytics .ranking { margin-bottom: 18px; }
.ranking .panel-heading { flex-wrap: wrap; }
.rank-body { padding: 12px 20px 14px; }
.rank-row { display: grid; grid-template-columns: minmax(0, 1fr) minmax(46px, 12%) minmax(70px, 12%); gap: 8px; align-items: center; text-align: right; min-height: 36px; }
.rank-row.scope { min-height: 24px; padding: 0; }
.rank-row > :first-child { text-align: left; }
.rank-label { display: flex; align-items: center; gap: 10px; font-size: 13px; }
.index { width: 21px; font-size: 12px; color: #4c62c8; background: #edf1ff; border-radius: 5px; line-height: 21px; text-align: center; }
.rank-label .track { flex: 1; margin: 0 0 0 auto; }
.rank-label span:nth-child(2) { min-width: 7em; }
.unknown { border-top: 1px solid var(--line); margin-top: 8px; padding-top: 6px; color: #647592; }
.rank-row button { justify-self: end; min-width: 36px; border-radius: 6px; border: 1px solid transparent; padding: 5px 8px; color: #415ed5; background: #f0f4ff; font-weight: 600; }
.rank-row .unresolved { color: #945512; background: #fff5e5; }
.rank-row button:disabled { background: transparent; color: #637492; }
.rank-row button:enabled:hover, .rank-row button[aria-pressed=true] { border-color: currentColor; }
.analytics .title small { white-space: normal; overflow-wrap: anywhere; font-weight: 400; }
#analytics-cases { scroll-margin-top: 88px; }
.table-wrap { container-type: inline-size; }
.analytics th, .analytics td { padding: 13px 20px; }
.analytics td { min-width: 90px; }
.analytics .title { min-width: 170px; max-width: 380px; overflow-wrap: anywhere; font-weight: 550; }
.analytics small { display: block; color: var(--soft); margin-top: 3px; white-space: nowrap; font-size: 11px; }
.analytics .pill { font-size: 11px; }
.analytics .empty-state { min-height: 140px; padding: 30px; }
.pager { display: flex; align-items: center; justify-content: end; gap: 12px; padding: 14px 20px; font-size: 12px; color: var(--ink); }
@container (max-width: 975px) {
  table, tbody { display: block; }
  thead { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
  tbody tr { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center;
    grid-template-areas: "title action" "created source" "reference reference" "latest latest" "repair repair";
    gap: 6px 10px; padding: 14px 16px; border-bottom: 1px solid var(--line); }
  .analytics td { padding: 0; border: 0; color: var(--soft); min-width: 0; }
  .analytics .title { grid-area: title; max-width: none; min-width: 0; font-size: 13px; color: #243552; }
  .action { grid-area: action; justify-self: end; }
  .created { grid-area: created; }
  .source { grid-area: source; justify-self: end; }
  .reference { grid-area: reference; }
  .latest { grid-area: latest; }
  .repair { grid-area: repair; }
  .reference, .latest, .repair { display: flex; gap: 7px; align-items: center; flex-wrap: wrap; }
  .reference::before { content: '参考答案'; }
  .latest::before { content: '最近复测'; }
  .repair::before { content: '修复进度'; }
  .analytics small { white-space: normal; margin: 0; overflow-wrap: anywhere; }
}
@media (max-width: 1200px) {
  .metrics { gap: 8px; }
  .metric { padding: 14px 10px; font-size: 12px; }
  .metric svg { right: 10px; }
  .filters { gap: 10px; padding: 14px; }
  .filters label { flex-basis: 130px; }
}
@media (max-width: 1010px) {
  .ratio { grid-column: 1 / -1; }
  .metrics { grid-template-columns: repeat(4, minmax(0, 1fr)); }
  .metric.TOTAL { grid-row: span 2; }
  .metric.TOTAL strong { font-size: 36px; }
  .charts { grid-template-columns: minmax(0, 1fr); }
  .sources { min-height: auto; padding: 22px 20px; }
}
@media (max-width: 620px) {
  .rank-body { padding: 12px; }
  .rank-label { gap: 6px; }
  .rank-label .track { display: none; }
  .filters label, .filters label:nth-child(-n+2) { flex-basis: 42%; }
  .metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .metric.TOTAL { grid-row: auto; grid-column: 1 / -1; }
  .metric.TOTAL strong, .metric strong { font-size: 23px; }
  .metric { padding: 12px; }
  .metric svg { bottom: 14px; }
  .filters .button-group { flex-wrap: wrap; }
  .filters .button { padding: 0 9px; }
  .analytics .panel-heading { padding: 12px; gap: 8px; }
  .trend-scroll { padding: 14px 10px; }
  .sources { padding: 18px 12px; }
  .pager { justify-content: center; padding: 12px 6px; gap: 8px; }
}
</style>
