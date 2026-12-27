<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { Box, Cpu, LoaderCircle, Plus, Send, ShieldCheck, X, Zap } from 'lucide-vue-next'
import { api, ApiError, type RecordData as R } from '../api'
import { agentSource } from '../modules/agentSources'
const props = defineProps<{ projectId: string; role: string; agents: R[] }>()
const emit = defineEmits<{ saved: [agent: R] }>()
const canRun = computed(() => ['ADMIN','DEVELOPER'].includes(props.role))
const dialog = ref<HTMLDialogElement>()
const selected = ref<R | null>(null)
const question = ref(''), busy = ref(''), error = ref(''), health = ref('')
const result = ref<R | null>(null)
const input = ref<HTMLTextAreaElement>()
const localModel = 'qwen2.5-1.5b-instruct'
const defaults = (adapter = 'LOCAL_QWEN') => ({
  name: '', adapter, model: localModel, variant: 'B', endpoint: '', secret_ref: '', timeout_seconds: 30,
  idempotent: false, capability: 'black_box', input_price: null as number | null,
  output_price: null as number | null, price_version: 'unknown',
})
const form = ref(defaults())
const local = computed(() => form.value.adapter === 'LOCAL_QWEN')
let generation = 0
function reset() {
  generation++
  form.value = defaults()
  selected.value = null
  result.value = null
  question.value = error.value = health.value = busy.value = ''
}
function changeAdapter() {
  form.value = { ...defaults(form.value.adapter), name: form.value.name }
  error.value = ''
}
watch(() => props.role, () => { dialog.value?.close(); reset() })
onBeforeUnmount(reset)
async function open(agent: R | null) {
  reset()
  selected.value = agent
  await nextTick()
  dialog.value?.showModal()
  input.value?.focus()
}
async function perform(action: 'save' | 'health' | 'ask') {
  if (busy.value) return
  const token = ++generation
  error.value = ''
  busy.value = action
  try {
    if (action === 'save') {
      const { name, model, adapter, timeout_seconds, ...other } = form.value
      const saved = await api('/agents','POST', {
        project_id: props.projectId, name, adapter, timeout_seconds, ...(local.value ? { model } : other),
      })
      if (token !== generation) return
      emit('saved', saved)
      selected.value = saved
      await nextTick()
      input.value?.focus()
      return
    }
    const path = '/agents/' + encodeURIComponent(selected.value!.id)
    if (action === 'health') {
      health.value = ''
      await api(path + '/health')
      if (token === generation) health.value = '服务已就绪，尚未验证本次生成。'
    } else {
      health.value = ''
      result.value = null
      const data = await api(path + '/test','POST', question.value.trim() ? { input: question.value } : undefined)
      if (token === generation) result.value = data
    }
  } catch (e) {
    if (token !== generation) return
    error.value = (e as Error).message
    if (action === 'ask' && e instanceof ApiError && e.payload?.error_code) result.value = e.payload
  } finally {
    if (token === generation) busy.value = ''
  }
}
</script>

<template>
  <div class="page-heading">
    <div><div class="eyebrow">AGENT CONNECTIONS</div><h1>Agent 接入中心</h1>
      <p>保存配置后，先试问一条问题，再选择配置运行评测。</p></div>
    <button v-if="role === 'ADMIN'" class="button primary" @click="open(null)"><Plus :size="17"/>添加配置</button>
  </div>
  <section v-if="!agents.length" class="panel empty-state">
    <Cpu :size="32"/><h3>当前项目还没有 Agent</h3>
    <p>{{ role === 'ADMIN' ? '添加配置，选择本地千问、通用 HTTP 或 MOCK 演示。' : '请联系项目管理员添加配置。' }}</p>
  </section>
  <div class="agent-grid">
    <section v-for="a in agents" :key="a.id" class="panel agent-card">
      <div class="agent-card-top">
        <div class="agent-logo"><component :is="a.adapter === 'LOCAL_QWEN' ? Cpu : Box" :size="26"/></div>
        <span class="pill" :class="a.adapter === 'MOCK' ? 'warning' : 'info'">{{ agentSource(a.adapter) }}</span>
      </div>
      <h2>{{ a.name }}</h2>
      <p>{{ a.adapter === 'MOCK' ? '自建模拟客服 · 版本 ' + a.variant : a.model || a.endpoint }}</p>
      <div class="agent-properties">
        <div><span>可观测能力</span><strong>{{ a.capability === 'instrumented' ? '步骤链路' : '黑盒输入输出' }}</strong></div>
        <div><span>请求超时</span><strong>{{ a.timeout_seconds }} 秒</strong></div>
        <template v-if="a.adapter === 'LOCAL_QWEN'">
          <div><span>温度 / top_p</span><strong>{{ a.temperature }} / {{ a.top_p }}</strong></div>
          <div><span>输出上限</span><strong>{{ a.max_tokens }} Token</strong></div>
        </template>
        <template v-else>
          <div><span>幂等声明</span><strong>{{ a.idempotent ? '支持' : '未声明' }}</strong></div>
          <div><span>价格版本</span><strong>{{ a.price_version }}</strong></div>
        </template>
      </div>
      <div class="config-hash" :title="a.config_hash"><ShieldCheck :size="14"/>{{ a.config_hash?.slice(0,24) }}</div>
      <button v-if="canRun" class="button secondary full" @click="open(a)"><Zap :size="16"/>测试连接与试问</button>
    </section>
  </div>
  <div class="info-callout"><ShieldCheck :size="19"/><div><strong>每次试问使用独立会话</strong>
    <p>试问用量单独记录，不创建评测批次或复测结论。模拟 Agent 仅供演示，外部 HTTP 会把问题发给配置的服务。</p></div></div>

  <dialog ref="dialog" class="modal" :aria-label="selected ? '单条试问' : '添加配置'" @close="reset">
    <button class="modal-close icon-button" aria-label="关闭弹窗" @click="dialog?.close()"><X :size="22"/></button>
    <template v-if="!selected">
      <div class="eyebrow">NEW AGENT SNAPSHOT</div><h2>添加 Agent 配置</h2>
      <form @submit.prevent="perform('save')">
        <fieldset :disabled="!!busy">
          <label>接入方式<select v-model="form.adapter" @change="changeAdapter">
            <option value="LOCAL_QWEN">本地千问</option><option value="HTTP">通用 HTTP</option><option value="MOCK">MOCK 演示</option>
          </select></label>
          <template v-if="local">
            <label>本机模型<select v-model="form.model" required><option :value="localModel">{{ localModel }}</option></select></label>
            <p class="note">由本地 AI 启动器提供，地址固定。每次只发送客服指令与当前问题，暂未接入业务手册或订单工具。</p>
          </template>
          <label>配置名称<input v-model="form.name" required maxlength="100" placeholder="例如，售后客服"/></label>
          <div class="form-row">
            <label v-if="form.adapter === 'MOCK'">模拟版本<select v-model="form.variant"><option>A</option><option>B</option></select></label>
            <label>超时 / 秒<input type="number" v-model.number="form.timeout_seconds" min="1" max="60" required/></label>
          </div>
          <template v-if="form.adapter === 'HTTP'">
            <label>接口地址<input v-model="form.endpoint" placeholder="http://允许列表中的固定IP:端口/agent" required/></label>
            <label>服务端密钥引用<input v-model="form.secret_ref" pattern="AGENT_SECRET_[A-Z0-9_]+" placeholder="AGENT_SECRET_CUSTOMER（请勿填写密钥）"/></label>
          </template>
          <template v-if="!local">
            <label>观测能力<select v-model="form.capability"><option value="black_box">黑盒 · 输入输出与总耗时</option><option value="instrumented">支持内部步骤 trace</option></select></label>
            <label class="checkbox"><input type="checkbox" v-model="form.idempotent"/>接口声明支持 Idempotency-Key 幂等执行</label>
            <div class="form-row"><label>输入价格 / 百万 Token<input type="number" min="0" step="any" v-model.number="form.input_price" placeholder="未知则留空"/></label>
              <label>输出价格 / 百万 Token<input type="number" min="0" step="any" v-model.number="form.output_price" placeholder="未知则留空"/></label></div>
            <label>价格表版本<input v-model="form.price_version"/></label>
          </template>
          <button class="button primary full" :disabled="!!busy">{{ busy ? '正在保存…' : '保存新配置' }}</button>
        </fieldset>
      </form>
    </template>
    <template v-else>
      <div class="eyebrow">SINGLE QUESTION</div><h2>单条试问 · {{ selected.name }}</h2>
      <div class="meta">
        <span class="pill info">{{ agentSource(selected.adapter) }}</span>
        <span>{{ selected.model || selected.endpoint || '模拟版本 ' + selected.variant }}</span>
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
        <small>试问编号 {{ result.request_id }}</small>
      </section>
    </template>
    <div v-if="error" class="error-box" role="alert">{{ result?.error_code }} {{ error }}</div>
  </dialog>
</template>

<style scoped>
dialog.modal { position: fixed; inset: 0; margin: auto; border: 0; color: inherit; width: min(570px, calc(100% - 24px)); overflow-wrap: anywhere; }
dialog::backdrop { background: #101b365c; backdrop-filter: blur(3px); }
fieldset { padding: 0; margin: 0; min-width: 0; border: none; }
.agent-card { min-width: 0; overflow-wrap: anywhere; }
.agent-card > p, .agent-properties span { color: #637492; }
.agent-properties strong { font-size: 12px; }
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
