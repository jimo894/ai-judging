<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Sparkles } from 'lucide-vue-next'
import { api, ApiError } from '../api'
import EvidencePanel from './ReasonEvidence.vue'
import { categories, categoryLabel, scenarioTags, type Category, type ReasonEvidence, type TrackingDetail } from '../modules/failureTracking'

type Evidence = { id: string; updated_at: string; status: string; reference_answer: string | null; actual_answer?: string | null; failure_reason: string | null }
type Draft = ReasonEvidence & {
  id: string; source: 'AI' | 'DEMO'; model?: string; draft: string
  category: Category | null; scenario_tags: string[]; current_category: Category | null
  current_tags: string[]; tracking_revision: number
}
const props = defineProps<{record: Evidence; disabled: boolean}>()
const emit = defineEmits<{confirmed: [record: typeof props.record]}>()
const active = defineModel<boolean>('active', {required: true})
const path = '/failure-cases/' + encodeURIComponent(props.record.id)
const mode = ref<'AI' | 'DEMO' | 'DISABLED' | ''>('')
const draft = ref<Draft | null>(null), reason = ref(''), error = ref(''), stale = ref(false)
const category = ref(''), tags = ref(''), conflict = ref(false), reloaded = ref(false)
const phase = ref<'idle' | 'loading' | 'generating' | 'saving'>('idle')
const busy = computed(() => phase.value !== 'idle' || props.disabled)
const prerequisite = computed(() => {
  if (props.record.status !== 'CONFIRMED' || !props.record.reference_answer?.trim()) return '请先在「编辑案例」中确认参考答案。'
  if (!props.record.actual_answer?.trim()) return '此案例缺少原始回答，无法起草。'
  return ''
})
async function loadMode() {
  phase.value = 'loading'; error.value = ''
  try { mode.value = (await api(path + '/reason-assistant')).mode }
  catch (e) { error.value = (e as Error).message }
  finally { phase.value = 'idle' }
}
onMounted(loadMode)
async function generate() {
  if (busy.value || prerequisite.value || draft.value || stale.value) return
  phase.value = 'generating'; error.value = ''; active.value = true
  try {
    const result: Draft = await api(path + '/reason-drafts', 'POST', {case_updated_at: props.record.updated_at})
    draft.value = result; reason.value = result.draft
    category.value = result.category || (categoryLabel(result.current_category) === '未分类' ? '' : result.current_category!)
    tags.value = (result.current_tags?.length ? result.current_tags : result.scenario_tags)?.join('，') || ''
    conflict.value = reloaded.value = false
  } catch (e) {
    error.value = (e as Error).message
    stale.value = e instanceof ApiError && e.code === 'CASE_CHANGED'
    active.value = false
  } finally { phase.value = 'idle' }
}
function close() {
  draft.value = null; reason.value = ''; active.value = false; conflict.value = false
  if (!stale.value) error.value = ''
}
async function refreshClassification() {
  if (!draft.value || busy.value) return
  phase.value = 'loading'
  try {
    const { tracking }: TrackingDetail = await api(path + '/tracking')
    draft.value.tracking_revision = tracking.revision
    draft.value.current_category = tracking.category
    draft.value.current_tags = tracking.scenario_tags || []
    reloaded.value = true; conflict.value = false; error.value = ''
  } catch (e) { error.value = (e as Error).message }
  finally { phase.value = 'idle' }
}
async function confirm() {
  if (busy.value || !draft.value || !reason.value.trim() || stale.value || conflict.value) return
  phase.value = 'saving'; error.value = ''
  try {
    const record = await api(path + '/reason-drafts/' + encodeURIComponent(draft.value.id) + '/confirm', 'POST', {
      failure_reason: reason.value, category: category.value || null, scenario_tags: scenarioTags(tags.value),
      revision: draft.value.tracking_revision,
    })
    close(); emit('confirmed', record)
  } catch (e) {
    error.value = (e as Error).message
    stale.value = e instanceof ApiError && e.code === 'CASE_CHANGED'
    conflict.value = e instanceof ApiError && e.code === 'TRACKING_CONFLICT'
  } finally { phase.value = 'idle' }
}
</script>

<template>
  <section class="reason-draft" aria-label="辅助起草失败原因" :aria-busy="busy">
    <div class="draft-head">
      <h3><Sparkles :size="16"/>辅助起草失败原因</h3>
      <span v-if="mode === 'DEMO'" class="pill warning">规则演示 · 未调用 AI</span>
      <span v-if="draft?.source === 'AI'" class="pill info">{{ draft.model }}</span>
    </div>
    <p v-if="prerequisite">{{ prerequisite }}</p>
    <p v-else-if="mode === 'DISABLED'">尚未配置分析模型，可在「编辑案例」中手动填写原因，在「修复跟踪」中确认分类。</p>
    <template v-else-if="mode">
      <p v-if="!draft">{{ mode === 'AI' ? '将把输入、原始回答、参考答案、通过标准及已有的异常轨迹类型和状态发送给分析模型。' : '用本地规则生成示例，供你体验审核流程。' }}确认前不会更改现有原因和分类。</p>
      <p role="status" v-if="phase === 'generating'">{{ mode === 'AI' ? '正在分析原始回答与参考答案…' : '正在生成演示草稿…' }}</p>
      <button v-else-if="!draft && !stale" class="button secondary" :disabled="busy" @click="generate">
        {{ mode === 'AI' ? 'AI 起草失败原因' : '生成演示草稿' }}
      </button>
      <form v-if="draft" @submit.prevent="confirm">
        <p>当前失败原因</p><div class="original">{{ record.failure_reason || '暂未填写' }}</div>
        <p>当前主类型 · {{ categoryLabel(draft.current_category) }}　业务场景 · {{ draft.current_tags?.join('、') || '无' }}</p>
        <p v-if="reloaded" role="status">已加载最新分类，保留了你的填写。请对照上方记录核对后再保存。</p>
        <div class="suggested">
          <strong>建议主类型 · {{ categoryLabel(draft.category) }}</strong>
          <span>建议业务场景 · {{ draft.scenario_tags?.join('、') || '无' }}</span>
        </div>
        <EvidencePanel :proposal="draft" />
        <label>失败原因草稿（可修改）<textarea v-model="reason" rows="4" required maxlength="10000" :disabled="busy"></textarea></label>
        <div class="choices">
          <label>确认主类型<select v-model="category" :disabled="busy">
            <option value="">未分类</option>
            <option v-for="(label, key) in categories" :key="key" :value="key">{{ label }}</option>
          </select></label>
          <label>业务场景标签<input v-model="tags" :disabled="busy" placeholder="逗号分隔，最多 8 个，每个最多 32 字"></label>
        </div>
        <p>请核对以上内容。确认后同步保存原因、主类型和业务场景标签，只有主类型计入排行。</p>
        <div class="button-group">
          <button class="button primary" :disabled="busy || stale || conflict || !reason.trim()">{{ phase === 'saving' ? '正在保存…' : '确认并保存失败原因和分类' }}</button>
          <button type="button" class="button secondary" :disabled="busy" @click="close">放弃草稿</button>
        </div>
      </form>
    </template>
    <p v-if="error" class="error-box" role="alert">{{ error }}
      <span v-if="!draft">可在「编辑案例」中填写原因，在「修复跟踪」中确认分类。</span>
      <button v-if="!mode" class="text-button" @click="loadMode">重试</button>
      <button v-if="draft && conflict" class="text-button" :disabled="busy" @click="refreshClassification">加载最新分类并保留填写</button>
    </p>
  </section>
</template>

<style scoped>
.reason-draft { border: 1px solid #dfe6fa; padding: 18px; margin-top: 22px; background: #f6f8ff; border-radius: 10px; }
.draft-head, h3 { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
h3 { color: #344f9b; font-size: 14px; }
p { color: #516384; font-size: 12px; line-height: 1.7; margin: 10px 0; }
.original { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.7; font-size: 13px; }
.suggested { display: flex; flex-wrap: wrap; gap: 8px 24px; font-size: 13px; color: #344f9b; }
.suggested, p { overflow-wrap: anywhere; }
.choices { display: grid; grid-template-columns: 1fr 2fr; gap: 12px; }
.choices label { margin: 0; min-width: 0; }
@media (max-width: 680px) { .choices { grid-template-columns: 1fr; } }
.button-group { flex-wrap: wrap; }
.error-box { color: #b23846; }
</style>
