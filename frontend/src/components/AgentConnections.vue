<script setup lang="ts">
import VerificationStatus from './VerificationStatus.vue'
import { computed, nextTick, ref, watch } from 'vue'
import { BookOpen, Box, Cpu, Plus, ShieldCheck, X, Zap } from 'lucide-vue-next'
import { api, type RecordData as R } from '../api'
import { agentSource } from '../modules/agentSources'
import AgentTrial from './AgentTrial.vue'
import AgentForm from './AgentForm.vue'
import AgentHistory from './AgentHistory.vue'
import Handbooks from './Handbooks.vue'

const props = defineProps<{ projectId: string; role: string; agents: R[] }>()
const emit = defineEmits<{ saved: [agent: R] }>()
const canRun = computed(() => ['ADMIN','DEVELOPER'].includes(props.role))
const creating = ref(false), setupError = ref('')
const pair = ref<R>()
async function createPair() {
  if (creating.value) return
  creating.value = true
  setupError.value = ''
  pair.value = undefined
  try {
    const data = await api('/agents/local-service-pair','POST',{project_id:props.projectId})
    if (props.role !== 'ADMIN') return
    emit('saved',data.A)
    emit('saved',data.B)
    pair.value = data
  } catch (e) { setupError.value = (e as Error).message }
  finally { creating.value = false }
}
const latest = computed(() => {
  const grouped = new Map<string,R>()
  for (const a of props.agents) {
    if ((grouped.get(a.series_id)?.version ?? 0) < a.version) grouped.set(a.series_id,a)
  }
  return Array.from(grouped.values())
})
const dialog = ref<HTMLDialogElement>()
const selected = ref<R>()
const mode = ref('')
const versions = computed(() => props.agents.filter(a => a.series_id === selected.value?.series_id).sort((a,b) => b.version - a.version))
watch(() => props.role, () => dialog.value?.close())
async function open(view: string, agent?: R) {
  mode.value = view
  selected.value = agent
  await nextTick()
  if (!dialog.value?.open) dialog.value?.showModal()
  dialog.value?.scrollTo(0,0)
}
function saved(agent: R) {
  emit('saved', agent)
  open('单条试问',agent)
}
</script>
<template>
  <div class="page-heading">
    <div><div class="eyebrow">AGENT CONNECTIONS</div><h1>Agent 接入中心</h1>
      <p>每个 Agent 展示最新版本。历史快照可单独试问，也可用于评测。</p></div>
    <div v-if="role === 'ADMIN'" class="button-group">
      <button class="button secondary" @click="open('业务手册')"><BookOpen :size="17"/>业务手册</button>
      <button class="button primary" @click="open('添加配置')"><Plus :size="17"/>添加配置</button></div>
  </div>
  <section v-if="projectId==='project-demo' && role==='ADMIN'" class="panel service">
    <div><h2>自建客服 Agent</h2>
      <p>本地千问 · 共用业务手册和模拟订单 · 仅系统提示词不同</p>
      <p v-if="pair" role="status">两份 v1 快照已就绪。重复创建会复用原配置，试问不创建批次。</p>
      <p v-if="setupError" class="error-box" role="alert">{{ setupError }}</p>
    </div>
    <div class="button-group">
      <template v-if="pair">
        <button v-for="side in ['A','B']" :key="side" class="text-button" @click="open('单条试问',pair[side])">试问 {{side}}</button>
      </template>
      <button class="button secondary" :disabled="creating" @click="createPair">{{creating?'正在创建…':'创建本地客服 A/B'}}</button>
    </div>
  </section>
  <section v-if="!agents.length" class="panel empty-state">
    <Cpu :size="32"/><h3>当前项目还没有 Agent</h3>
    <p>{{ role === 'ADMIN' ? '添加配置，选择本地模型、外部服务或 MOCK 演示。' : '请联系项目管理员添加配置。' }}</p>
  </section>
  <div class="agent-grid">
    <section v-for="a in latest" :key="a.id" class="panel agent-card">
      <div class="agent-card-top">
        <div class="agent-logo"><component :is="a.adapter === 'LOCAL_QWEN' ? Cpu : Box" :size="26"/></div>
        <span class="pill" :class="a.adapter === 'MOCK' ? 'warning' : 'info'">{{ agentSource(a.adapter) }} · v{{ a.version }}</span>
      </div>
      <h2>{{ a.name }}</h2>
      <p v-if="a.template">自建客服 · 程序查询只读模拟订单</p>
      <p>{{ a.adapter === 'MOCK' ? '自建模拟客服 · 版本 ' + a.variant : a.model || '外部应用管理模型与知识库' }}</p>
      <VerificationStatus :agent="a"/>
      <div class="agent-properties">
        <div><span>可观测能力</span><strong>{{ a.capability === 'instrumented' ? '步骤链路' : '黑盒输入输出' }}</strong></div>
        <div><span>请求超时</span><strong>{{ a.timeout_seconds }} 秒</strong></div>
        <template v-if="a.model">
          <div><span>温度 / top_p</span><strong>{{ a.temperature ?? '默认' }} / {{ a.top_p ?? '默认' }}</strong></div>
          <div><span>输出上限</span><strong>{{ a.max_tokens }} Token</strong></div>
        </template>
        <template v-else>
          <div><span>幂等声明</span><strong>{{ a.idempotent ? '支持' : '未声明' }}</strong></div>
          <div><span>创建人</span><strong>{{ a.created_by || "历史配置" }}</strong></div>
        </template>
      </div>
      <div class="card-actions">
        <button class="text-button" @click="open('版本历史',a)">版本历史</button>
        <button v-if="role === 'ADMIN'" class="text-button" @click="open('发布新版本',a)">发布新版本</button>
        <button v-if="role === 'ADMIN'" class="text-button" @click="open('复制配置',a)">复制配置</button>
      </div>
      <div class="config-hash" :title="a.config_hash"><ShieldCheck :size="14"/>{{ a.config_hash?.slice(0,24) }}</div>
      <button v-if="canRun" class="button secondary full" @click="open('单条试问',a)"><Zap :size="16"/>测试连接与试问</button>
    </section>
  </div>
  <div class="info-callout"><ShieldCheck :size="19"/><div><strong>每次试问使用独立会话</strong>
    <p>试问用量单独记录，不创建评测批次或复测结论。模拟 Agent 仅供演示，外部接入会把问题发给配置的服务。</p></div></div>

  <dialog ref="dialog" class="modal" :class="{wide: mode === '版本历史'}" :aria-label="mode" @close="mode='';selected=undefined">
    <button class="modal-close icon-button" aria-label="关闭弹窗" @click="dialog?.close()"><X :size="22"/></button>
    <AgentTrial v-if="mode==='单条试问' && selected" :selected="selected" @verified="emit('saved',$event)"/>
    <Handbooks v-else-if="mode==='业务手册' && role==='ADMIN'" :project-id="projectId"/>
    <AgentHistory v-else-if="mode==='版本历史' && selected" :versions="versions" :role="role" :initial="selected"
      @test="open('单条试问',$event)" @copy="open('复制配置',$event)" @saved="saved"/>
    <AgentForm v-else-if="mode && role==='ADMIN'" :project-id="projectId" :mode="mode" :base="selected" @saved="saved"/>
  </dialog>
</template>

<style scoped>
dialog.modal { position: fixed; inset: 0; margin: auto; border: 0; color: inherit; width: min(570px, calc(100% - 24px)); overflow-wrap: anywhere; }
dialog::backdrop { background: #101b365c; backdrop-filter: blur(3px); }
.agent-card { min-width: 0; overflow-wrap: anywhere; }
.service {display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap;padding:20px;margin-bottom:18px}
.service p {margin:6px 0 0;color:#516386;font-size:13px;line-height:1.65}
.service .error-box {color:#a52430}
.agent-card > p, .agent-properties span { color: #637492; }
.agent-properties strong { font-size: 12px; }
dialog.modal.wide { max-width: 890px; width: min(890px,calc(100% - 24px)) }
.card-actions,.button-group { display: flex; flex-wrap: wrap; gap: 12px; }
.card-actions { margin-top: 16px; justify-content: space-between }
@media(max-width:650px){ .page-heading{align-items:flex-start;flex-direction:column;gap:15px} }
</style>
