<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, type RecordData as R } from '../api'

const props = defineProps<{ projectId: string; mode: string; base?: R }>()
const emit = defineEmits<{ saved: [agent:R] }>()
const books = ref<R[]>([])
const form = ref<R>({})
const loading = ref(true), ready = ref(false), saving = ref(false), error = ref('')
const service = computed(() => form.value.adapter === 'CUSTOMER_SERVICE_V1')
const adapter = computed(() => service.value ? form.value.provider : form.value.adapter)
const local = computed(() => adapter.value === 'LOCAL_QWEN')
const openai = computed(() => adapter.value === 'OPENAI')
const dify = computed(() => adapter.value?.startsWith('DIFY_'))
const workflow = computed(() => adapter.value === 'DIFY_WORKFLOW')
const vendor = computed(() => openai.value || dify.value || adapter.value === 'COZE')
const endpoints = ref<R[]>([])
const approved = computed(() => endpoints.value.filter(e => e.adapter === adapter.value &&
  (adapter.value !== 'COZE' || e.region === form.value.region)))
const addresses = computed(() => [...new Set(approved.value.map(e=>e.endpoint))])
const references = computed(() => approved.value.filter(e=>e.endpoint === form.value.endpoint).map(e=>e.secret_ref))
function resetProvider() {
  const a = form.value
  a.endpoint = ''
  a.secret_ref = ''
  a.model = local.value ? 'qwen2.5-1.5b-instruct' : ''
  a.sampling = true
}
const copying = props.mode === '复制配置'
function defaults(adapter = 'LOCAL_QWEN', name = '') {
  return { name, adapter, provider:'LOCAL_QWEN', region:'CN', endpoint:'', secret_ref:'',
    sampling:true, limit_field:'max_tokens', model:adapter==='OPENAI' ? '' : 'qwen2.5-1.5b-instruct',
    output_path:adapter==='DIFY_WORKFLOW'?'text':'answer', input_variable:adapter==='DIFY_WORKFLOW'?'query':'', timeout_seconds:30, variant:'B',
    system_prompt:'你是在线客服。请用简洁、礼貌的中文直接回答客户的问题。信息不足时请说明并追问必要信息，不编造业务政策、订单状态或承诺。',
    temperature:0, top_p:1, max_tokens:192, knowledge_id:'', capability:'black_box', idempotent:false,
    currency:'CNY', price_version:'unknown' }
}
async function load() {
  loading.value = true
  error.value = ''
  try {
    const [list, services, base] = await Promise.all([api('/handbooks?project_id='+props.projectId),
      api('/agent-endpoints?project_id='+props.projectId),
      props.base ? api('/agents/'+props.base.id) : null])
    endpoints.value = services
    books.value = list.reverse()
    form.value = { ...defaults(), ...base, change_note: copying ? '复制自 '+base.id : '' }
    if (base?.template) Object.assign(form.value,{adapter:base.template,provider:base.adapter})
    for (const k of ['inputs','request_map','response_map'])
      form.value[k] = base?.[k] ? JSON.stringify(base[k],null,2) : ''
    if (copying) form.value.name = base.name.slice(0,95)+' · 副本'
    ready.value = true
  } catch(e) { error.value = (e as Error).message }
  finally { loading.value = false }
}
onMounted(load)
async function save() {
  if (saving.value) return
  saving.value = true
  error.value = ''
  const a = form.value
  const data:R = { project_id:props.projectId }
  const keys = ['adapter','name','timeout_seconds','currency','price_version','input_price','output_price','change_note']
  if (vendor.value || adapter.value === 'HTTP') keys.push('endpoint','secret_ref')
  if (local.value || openai.value) {
    keys.push('model','system_prompt','max_tokens','knowledge_id')
    if (openai.value) keys.push('limit_field','sampling')
    if (local.value || a.sampling) keys.push('temperature','top_p')
  } else if (adapter.value === 'MOCK') keys.push('variant')
  else {
    keys.push('knowledge_version','knowledge_source','tool_version')
    if (dify.value) keys.push('user_id','input_variable','output_path')
    else if (adapter.value === 'COZE') keys.push('region','user_id','bot_id')
    else keys.push('idempotent','capability')
  }
  for (const k of keys) if (a[k] != null && a[k] !== '') data[k] = a[k]
  for (const k of dify.value ? ['inputs'] : adapter.value==='HTTP' ? ['request_map','response_map'] : []) {
    if (!a[k]?.trim()) continue
    try { data[k] = JSON.parse(a[k]) }
    catch { error.value = k+' 需要有效的 JSON 对象'; saving.value=false; return }
  }
  if (service.value) Object.assign(data,{adapter:adapter.value,template:a.adapter,tool_version:'orders-v1'})
  if (props.base) data[copying ? 'copied_from_id' : 'parent_id'] = props.base.id
  try { emit('saved', await api('/agents','POST',data)) }
  catch(e) { error.value = (e as Error).message }
  finally { saving.value = false }
}
</script>
<template>
  <div class="eyebrow">AGENT SNAPSHOT</div>
  <h2>{{ mode }}<span v-if="base"> · 基于 v{{base.version}}</span></h2>
  <p v-if="loading" role="status">正在加载配置…</p>
  <form v-else-if="ready" @submit.prevent="save">
    <fieldset :disabled="saving">
      <div class="form-row">
        <label>接入方式<select v-model="form.adapter" @change="form=defaults(form.adapter,form.name)">
          <option value="LOCAL_QWEN">本地千问</option><option value="CUSTOMER_SERVICE_V1">自建客服 Agent</option>
          <option value="OPENAI">OpenAI 兼容</option>
          <option value="DIFY_CHAT">Dify 对话</option><option value="DIFY_WORKFLOW">Dify 工作流</option>
          <option value="COZE">Coze 智能体</option>
          <option value="HTTP">通用 HTTP</option><option value="MOCK">MOCK 演示</option>
        </select></label>
        <label>配置名称<input v-model.trim="form.name" required maxlength="100" placeholder="例如，售后客服"/></label>
      </div>
      <label v-if="service">客服底层模型服务<select v-model="form.provider" @change="resetProvider">
        <option value="LOCAL_QWEN">本地千问</option><option value="OPENAI">OpenAI 兼容</option>
      </select></label>
      <template v-if="vendor">
        <label v-if="adapter==='COZE'">部署区域<select v-model="form.region" @change="resetProvider">
          <option value="CN">中国区</option><option value="GLOBAL">国际区</option>
        </select></label>
        <label>获准服务地址<select v-model="form.endpoint" required @change="form.secret_ref=''">
          <option value="">请选择服务</option><option v-for="url in addresses" :key="url">{{url}}</option>
        </select></label>
        <label>服务端密钥引用<select v-model="form.secret_ref" required>
          <option value="">请选择密钥引用</option><option v-for="key in references" :key="key">{{key}}</option>
        </select></label>
        <p v-if="!approved.length" role="status">未配置 · 请在服务端为此项目设置 AGENT_ALLOWED_ORIGINS 和 AGENT_HTTP_BINDINGS。</p>
        <p v-else>试问和评测会向上述服务发送问题。请仅使用获准的测试数据。协议测试通过不代表已完成供应商联调。</p>
        <label v-if="!openai">测试用户标识<input required v-model.trim="form.user_id" maxlength="128" placeholder="请用专用测试身份"/></label>
        <label v-if="adapter==='COZE'">智能体 ID<input required v-model.trim="form.bot_id" maxlength="64" inputmode="numeric" pattern="[0-9]+"/></label>
        <template v-if="dify">
          <label>问题输入变量<input v-model.trim="form.input_variable" :required="workflow" maxlength="64" :placeholder="workflow?'例如 question':'可留空，对话始终发送 query'"/></label>
          <label>固定业务变量（JSON，可选）<textarea rows="2" v-model="form.inputs" placeholder='{"channel":"demo"}'/></label>
          <label>回答路径（相对 {{workflow?'data.outputs':'响应根对象'}}）<input required v-model.trim="form.output_path" maxlength="200"/></label>
          <p>仅支持 blocking 模式。每题独立请求，固定变量只允许短文本、数字或布尔值。</p>
        </template>
      </template>
      <template v-if="local || openai">
        <template v-if="local">
          <label>本机模型<select v-model="form.model" required><option>qwen2.5-1.5b-instruct</option></select></label>
          <p>本地服务地址由启动器固定。平台控制以下参数，部署版本以服务明确返回的信息为准。</p>
        </template>
        <template v-else>
          <label>模型 ID<input required v-model.trim="form.model" maxlength="200" placeholder="填写端点支持的模型 ID"/></label>
          <label>输出限制字段<select v-model="form.limit_field"><option>max_tokens</option><option>max_completion_tokens</option></select></label>
          <label class="checkbox"><input type="checkbox" v-model="form.sampling"/>发送温度与 top_p</label>
        </template>
        <label>系统提示词<textarea rows="4" v-model="form.system_prompt" maxlength="10000" required/></label>
        <div class="form-row">
          <label v-if="local || form.sampling">温度<input type="number" min="0" max="2" step="any" required v-model.number="form.temperature"/></label>
          <label v-if="local || form.sampling">top_p<input type="number" min="0.000001" max="1" step="any" required v-model.number="form.top_p"/></label>
          <label>输出上限（Token）<input type="number" min="1" :max="local?8192:131072" required v-model.number="form.max_tokens"/></label>
        </div>
        <label>业务手册版本<select v-model="form.knowledge_id" :required="service"><option value="">{{service?'请选择已发布的手册':'不注入手册'}}</option>
          <option v-for="b in books" :key="b.id" :value="b.id">{{ b.name }} · v{{ b.version }} · {{ b.content_hash.slice(0,10) }}</option>
        </select></label>
        <p>{{ books.length ? '所选手册将全文发送。' : '可先在接入中心发布业务手册。' }}{{local?'上下文上限 8192 Token，超出预算时需缩短内容。':'请确认手册和模拟订单允许发送至外部模型。'}}</p>
        <p v-if="service">客服程序调用工具 query_order，按订单号只读查询模拟数据 orders-v1。请勿输入真实订单资料。</p>
      </template>
      <template v-else-if="adapter!=='MOCK'">
        <template v-if="adapter==='HTTP'">
        <label>接口地址<input v-model.trim="form.endpoint" required type="url" placeholder="http://允许列表中的固定IP:端口/agent"/></label>
        <label>服务端密钥引用<input v-model.trim="form.secret_ref" pattern="AGENT_SECRET_[A-Z0-9_]+" placeholder="AGENT_SECRET_CUSTOMER（请勿填写密钥）"/></label>
        <label>观测能力<select v-model="form.capability"><option value="black_box">黑盒 · 输入输出与总耗时</option><option value="instrumented">支持内部步骤 trace</option></select></label>
        <label class="checkbox"><input type="checkbox" v-model="form.idempotent"/>接口声明支持 Idempotency-Key 幂等执行</label>
        <label>请求映射（JSON，可选）<textarea rows="2" v-model="form.request_map" placeholder='{"input":"payload.question","request_id":"id"}'/></label>
        <label>响应映射（JSON，可选）<textarea rows="2" v-model="form.response_map" placeholder='{"output":"data.0.answer","total_tokens":"stats.total"}'/></label>
        <p>留空沿用标准协议。自定义请求必须映射 input，另可选 request_id、case_id、session_id、context。响应支持点分路径及数组下标。</p>
        </template>
        <p>外部应用自行管理模型、提示词、知识库和工具。以下登记信息未经平台核实，不随请求发送。</p>
        <div class="form-row">
          <label>外部知识库版本<input v-model.trim="form.knowledge_version" :required="!!form.knowledge_source" maxlength="100"/></label>
          <label>版本来源<input v-model.trim="form.knowledge_source" :required="!!form.knowledge_version" maxlength="200" placeholder="例如，应用发布记录"/></label>
        </div>
        <label>外部工具版本<input v-model.trim="form.tool_version" maxlength="100"/></label>
      </template>
      <label v-else>模拟版本<select v-model="form.variant"><option>A</option><option>B</option></select></label>
      <div class="form-row">
        <label>超时 / 秒<input type="number" v-model.number="form.timeout_seconds" min="1" max="60" required/></label>
        <label>币种<select v-model="form.currency"><option>CNY</option><option>USD</option><option>EUR</option></select></label>
        <label>价格表版本<input v-model.trim="form.price_version" maxlength="100" required/></label>
      </div>
      <div class="form-row">
        <label>输入单价 / 百万 Token<input type="number" min="0" step="any" v-model.number="form.input_price" placeholder="未知则留空"/></label>
        <label>输出单价 / 百万 Token<input type="number" min="0" step="any" v-model.number="form.output_price" placeholder="未知则留空"/></label>
      </div>
      <label>变更说明<input v-model.trim="form.change_note" maxlength="500" :required="!!base" placeholder="记录变更目的，便于回溯"/></label>
      <button class="button primary full">{{ saving ? '正在保存…' : base && !copying ? '发布新版本' : '保存新配置' }}</button>
    </fieldset>
  </form>
  <div v-if="error" class="error-box" role="alert">{{ error }} <button v-if="!ready" class="text-button" @click="load">重新加载</button></div>
</template>
<style scoped>
fieldset { margin:0; padding:0; border:none; min-width:0 }
p {font-size:12px; line-height:1.65; color:#596b88; margin:0 0 14px}
select {text-overflow:ellipsis;max-width:100%}
label, input, select, textarea {min-width:0}
@media(max-width:560px){.form-row{display:grid;grid-template-columns:minmax(0,1fr);gap:0;align-items:stretch}}
.error-box {margin-top:10px}
</style>
