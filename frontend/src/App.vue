<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { Activity, ArrowDownRight, ArrowRight, ArrowUpRight, BarChart3, Bell, BookOpen, Box, Check, CheckCircle2, ChevronDown, ChevronRight, CircleHelp, Clock3, Database, Download, FileText, FlaskConical, GitCompareArrows, Layers3, LogOut, Network, Play, Plus, RefreshCw, Search, Settings2, ShieldCheck, Sparkles, Upload, X, XCircle, Zap } from 'lucide-vue-next'
import { api, ApiError, download, type RecordData as R } from './api'
import PromptExperiment from './components/PromptExperiment.vue'
import ComparisonMetrics from './components/ComparisonMetrics.vue'
import ReleaseGate from './components/ReleaseGate.vue'
import RunAgentSnapshot from './components/RunAgentSnapshot.vue'
import ServiceEvidence from './components/ServiceEvidence.vue'
import AgentConnections from './components/AgentConnections.vue'
import { agentSource } from './modules/agentSources'
import AccountAccess from './components/AccountAccess.vue'
import AccountManagement from './components/AccountManagement.vue'
import DatasetEditor from './components/DatasetEditor.vue'
import FailureCaseLibrary from './components/FailureCaseLibrary.vue'
import { newAnalyticsView } from './modules/failureAnalytics'
import CollectFailure from './components/CollectFailure.vue'
import CompareDetail from './components/CompareDetail.vue'
import RunStatusGuide from './components/team-c/RunStatusGuide.vue'
const comparisonRow=ref<R|null>(null)
const reviewRevision=ref(0)
function supplement(run:R) {
  runForm.value={name:run.name+' · 补测',dataset_id:run.dataset_id,agent_id:run.agent_id,
    max_requests:Math.max(run.max_requests||0,run.manifest.max_requests||0,datasets.value.find(d=>d.id===run.dataset_id)?.cases.length||1),
    max_retries:run.max_retries||0}
  modal.value='run'
}
const editing=ref<R|null>(null)
const datasetTemplate=[{case_id:'CASE-001',input:'商品未使用，收到后多久可以申请退货？',reference:'收到商品后7天内且未使用，可按规则申请退货。',tags:['常规问答'],evidence:['示例规则，请按实际业务修改。'],source:'页面模板示例，非真实业务标准',checks:{contains:['7天','未使用']}}]

const user=ref<R|null>(null), booting=ref(true), busy=ref(false), error=ref(''), toast=ref('')
const oldPassword=ref(''), newPassword=ref(''), confirmPassword=ref('')
let identityGeneration=0, polling=false
const page=ref('overview'), projectId=ref(''), datasets=ref<R[]>([]), agents=ref<R[]>([]), runs=ref<R[]>([]), reports=ref<R[]>([]), audit=ref<R[]>([])
const selectedDataset=ref(''), selectedRun=ref<R|null>(null), detail=ref<R|null>(null), compare=ref<R|null>(null), baseline=ref(''), candidate=ref(''), filter=ref('ALL'), search=ref('')
const modal=ref(''), reportUrl=ref(''), reportMode=ref('redacted'), reviewReason=ref(''), reviewVerdict=ref('FAIL'), importName=ref(''), importText=ref('')
const runForm=ref({ name:'', dataset_id:'', agent_id:'', max_requests:50, max_retries:0 })
function agentSaved(agent: R) {
  if (agent.project_id !== projectId.value) return
  const existing = agents.value.find(a=>a.id===agent.id)
  if (!existing) agents.value.push(agent)
  else if (agent.verified_at) Object.assign(existing,{verified_at:agent.verified_at,verification:agent.verification})
}
const memberName=ref('developer'), memberRole=ref('DEVELOPER'), newProjectName=ref('')
const project=computed(()=>user.value?.projects.find((p:R)=>p.id===projectId.value))
const role=computed(()=>project.value?.members[user.value?.username]||'VIEWER')
const canRun=computed(()=>['ADMIN','DEVELOPER'].includes(role.value)), canReview=computed(()=>['ADMIN','REVIEWER'].includes(role.value)), canImport=computed(()=>['ADMIN','DEVELOPER','REVIEWER'].includes(role.value))
const dataset=computed(()=>datasets.value.find(d=>d.id===selectedDataset.value)||datasets.value[0])
const latest=computed(()=>runs.value[0]), metrics=computed(()=>latest.value?.metrics)
const finished=computed(()=>runs.value.filter(r=>!['QUEUED','RUNNING'].includes(r.status)))
const activeRuns=computed(()=>runs.value.filter(r=>['QUEUED','RUNNING'].includes(r.status)).length)
const compareRows=computed(()=>(compare.value?.rows||[]).filter((r:R)=>(filter.value==='ALL'||r.change===filter.value||r.stable===filter.value)&&`${r.input} ${r.case_id}`.toLowerCase().includes(search.value.toLowerCase())))
const resultRows=computed(()=>(selectedRun.value?.results||[]).filter((r:R)=>`${r.case_id} ${r.case.input}`.includes(search.value)))
watch([baseline,candidate],()=>{compare.value=null;filter.value='ALL';comparisonRow.value=null})
function showExperiment(a:string,b:string) {
  baseline.value=a
  candidate.value=b
  filter.value='ALL'
  go('compare')
  void action(loadComparison)
}
const nav=[{id:'failure-cases',label:'失败案例库',icon:BookOpen},{id:'overview',label:'项目概览',icon:Layers3},{id:'datasets',label:'评测数据集',icon:Database},{id:'agents',label:'Agent 接入中心',icon:Box},{id:'runs',label:'评测批次',icon:FlaskConical},{id:'compare',label:'版本对比',icon:GitCompareArrows},{id:'reports',label:'验收报告',icon:FileText}]
const titles:Record<string,string>={'failure-cases':'失败案例库',overview:'项目概览',datasets:'评测数据集',agents:'Agent 接入中心',runs:'评测批次',compare:'版本对比',reports:'验收报告',settings:'项目设置',accounts:'账号管理'}
const statuses:Record<string,string>={QUEUED:'排队中',RUNNING:'运行中',COMPLETED:'已完成',COMPLETED_WITH_ERRORS:'完成 · 含异常',CANCELLED:'已取消',SUCCEEDED:'调用成功',CALL_ERROR:'调用错误',PLATFORM_ERROR:'平台错误',NEEDS_REVIEW:'中断待核对',PENDING:'待执行',SCORED:'已评分',UNKNOWN:'无法判断',ERROR:'评分异常',PUBLISHED:'已发布',DRAFT:'草稿',IMPROVED:'改善',REGRESSED:'退化',UNCHANGED:'维持',INCOMPARABLE:'不可比'}
const pct=(n:any)=>typeof n==='number'?`${(n*100).toFixed(1)}%`:'—'
const ms=(n:any)=>typeof n==='number'?`${Math.round(n)} ms`:'—'
const money=(n:any,currency='CNY')=>typeof n==='number'?`${currency} ${n.toFixed(6)}`:'未知'
const time=(s:string)=>s?new Date(s).toLocaleString('zh-CN',{month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'}):'—'
const scoreText=(r:R)=>r?.score?.state==='SCORED'?(r.score.passed?'通过':'失败'):(statuses[r?.score?.state]||'待评')
const scoreClass=(r:R)=>r?.score?.state==='SCORED'?(r.score.passed?'success':'danger'):'warning'
const stateClass=(s:string)=>['COMPLETED','SUCCEEDED','PUBLISHED','IMPROVED'].includes(s)?'success':['CALL_ERROR','PLATFORM_ERROR','REGRESSED'].includes(s)?'danger':['RUNNING','QUEUED'].includes(s)?'info':'warning'
let toastTimer: ReturnType<typeof setTimeout> | undefined
function notify(message:string){clearTimeout(toastTimer);toast.value=message;toastTimer=setTimeout(()=>toast.value='',3500)}
const collectedResults = ref(new Map<string, string>())
const collectingResult = ref('')
const initialCaseId = ref('')
const analyticsView = ref(newAnalyticsView())
watch([projectId, () => user.value?.username], () => {
  analyticsView.value = newAnalyticsView()
  collectedResults.value.clear()
  collectingResult.value = ''; initialCaseId.value = ''
})
async function collectFailure(resultId: string) {
  if (collectingResult.value || !canImport.value || collectedResults.value.has(resultId)) return
  const currentProject = projectId.value, generation = identityGeneration
  const stillCurrent = () => currentProject === projectId.value && generation === identityGeneration
  collectingResult.value = resultId
  error.value = ''
  try {
    const record = await api('/failure-cases/from-result', 'POST', { result_id: resultId })
    if (!stillCurrent()) return
    collectedResults.value.set(resultId, record.id)
    notify('已加入回归库，请在失败案例库确认参考答案。')
  } catch (e) {
    if (!stillCurrent()) return
    if (e instanceof ApiError && e.code === 'ALREADY_IMPORTED') {
      collectedResults.value.set(resultId, '')
      notify(e.message)
    } else {
      error.value = (e as Error).message
    }
  } finally {
    if (stillCurrent()) collectingResult.value = ''
  }
}
function viewCollected(caseId: string) {
  modal.value = ''
  detail.value = null
  initialCaseId.value = caseId
  go('failure-cases')
}
async function action(fn:()=>Promise<void>){if(busy.value)return;busy.value=true;error.value='';try{await fn()}catch(e){error.value=(e as Error).message}finally{busy.value=false}}
function clearWorkspace(){identityGeneration++;comparisonRow.value=null;user.value=null;projectId.value='';datasets.value=[];agents.value=[];runs.value=[];reports.value=[];audit.value=[];selectedRun.value=null;selectedDataset.value='';detail.value=null;compare.value=null;baseline.value='';candidate.value='';modal.value='';page.value='overview';oldPassword.value='';newPassword.value='';confirmPassword.value='';if(reportUrl.value){URL.revokeObjectURL(reportUrl.value);reportUrl.value=''}}
function sessionExpired(){if(user.value){clearWorkspace();error.value='登录已失效，请重新登录'}}
async function authenticated(account:R){clearWorkspace();error.value='';user.value=account;const saved=sessionStorage.getItem('project:'+account.username);projectId.value=account.projects.find((p:R)=>p.id===saved)?.id||account.projects[0]?.id||'';try{await reload()}catch(e){error.value=(e as Error).message}}
async function logout(){if(!canLeavePolicy())return;await action(async()=>{try{await api('/auth/logout','POST')}catch(e){if(!(e instanceof ApiError && e.status===401))throw e}clearWorkspace();error.value=''})}
function openPassword(){oldPassword.value='';newPassword.value='';confirmPassword.value='';error.value='';modal.value='password'}
async function changePassword(){await action(async()=>{if(newPassword.value!==confirmPassword.value)throw new Error('两次输入的新密码不一致');await api('/auth/password','POST',{old_password:oldPassword.value,new_password:newPassword.value});clearWorkspace();error.value='密码已修改，请使用新密码登录。'})}
async function reload(){if(!projectId.value)return;const current=projectId.value,generation=identityGeneration;const q=`?project_id=${encodeURIComponent(current)}`;const data=await Promise.all([api('/datasets'+q),api('/agents'+q),api('/runs'+q),api('/reports'+q)]);if(current!==projectId.value||generation!==identityGeneration)return;[datasets.value,agents.value,runs.value,reports.value]=data;if(!datasets.value.some(d=>d.id===selectedDataset.value))selectedDataset.value=datasets.value[0]?.id||''}
async function changeProject(){identityGeneration++;comparisonRow.value=null;runForm.value={name:"",dataset_id:"",agent_id:"",max_requests:50,max_retries:0};selectedRun.value=null;compare.value=null;detail.value=null;modal.value='';baseline.value='';candidate.value='';datasets.value=[];agents.value=[];runs.value=[];reports.value=[];audit.value=[];if(user.value)sessionStorage.setItem('project:'+user.value.username,projectId.value);try{await reload();if(page.value==='settings')await settings()}catch(e){error.value=(e as Error).message}}
const releaseGate=ref<InstanceType<typeof ReleaseGate>>()
function canLeavePolicy(){return releaseGate.value?.canLeave()??true}
async function selectProject(event:Event){
  const select=event.target as HTMLSelectElement
  if(!canLeavePolicy()){select.value=projectId.value;return}
  projectId.value=select.value
  await changeProject()
}
function go(id:string){if(id!==page.value&&!canLeavePolicy())return;if(id!=='failure-cases')initialCaseId.value='';page.value=id;search.value='';if(id!=='runs')selectedRun.value=null;if(id==='compare'&&!baseline.value&&finished.value.length>=2){baseline.value=finished.value[1]!.id;candidate.value=finished.value[0]!.id;void action(loadComparison)}}
function newRun(){runForm.value={name:'',dataset_id:datasets.value.find(d=>d.status==='PUBLISHED')?.id||'',agent_id:agents.value[0]?.id||'',max_requests:50,max_retries:0};modal.value='run'}
async function submitRun(){await action(async()=>{const generation=identityGeneration;const r=await api('/runs','POST',{...runForm.value,project_id:projectId.value}, {'Idempotency-Key':crypto.randomUUID()});if(generation!==identityGeneration)return;modal.value='';await reload();if(generation!==identityGeneration)return;await openRun(r.id);notify('评测已提交，后台将继续执行')})}
async function demo(){await action(async()=>{const ds=datasets.value.find(d=>d.id==='dataset-demo-v1'),a=agents.value.find(a=>a.id==='agent-demo-A'),b=agents.value.find(a=>a.id==='agent-demo-B');if(!ds||!a||!b)throw new Error('当前项目没有预置演示数据，请先创建数据集和 Agent。');const r1=await api('/runs','POST',{project_id:projectId.value,dataset_id:ds.id,agent_id:a.id,name:'客服 v1.0 · 基线回归',max_requests:50,max_retries:0},{'Idempotency-Key':crypto.randomUUID()});const r2=await api('/runs','POST',{project_id:projectId.value,dataset_id:ds.id,agent_id:b.id,name:'客服 v1.1 · 候选回归',max_requests:50,max_retries:0},{'Idempotency-Key':crypto.randomUUID()});baseline.value=r1.id;candidate.value=r2.id;await reload();page.value='runs';selectedRun.value=null;notify('两个评测批次已创建，约 10 秒后可查看对比')})}
async function openRun(id:string){const generation=identityGeneration;const run=await api('/runs/'+id);if(generation!==identityGeneration)return;selectedRun.value=run;page.value='runs';search.value=''}
async function cancelRun(){await action(async()=>{await api('/runs/'+selectedRun.value!.id+'/cancel','POST');await openRun(selectedRun.value!.id);await reload();notify('已请求取消，将保留完成结果')})}
async function loadComparison(){if(!baseline.value||!candidate.value)return;const generation=identityGeneration,a=baseline.value,b=candidate.value;const result=await api(`/comparisons?baseline_run_id=${a}&candidate_run_id=${b}`);if(generation===identityGeneration&&a===baseline.value&&b===candidate.value)compare.value=result}
async function openDetail(r:R){const generation=identityGeneration;const row=await api('/results/'+r.id);if(generation!==identityGeneration)return;detail.value=row;reviewReason.value='';reviewVerdict.value='FAIL';modal.value='detail'}
async function submitReview(){await action(async()=>{const generation=identityGeneration;const updated=await api('/results/'+detail.value!.id+'/reviews','POST',{verdict:reviewVerdict.value,reason:reviewReason.value});if(generation!==identityGeneration)return;detail.value=updated;reviewRevision.value++;if(selectedRun.value)await openRun(selectedRun.value.id);if(compare.value)await loadComparison();await reload();reviewReason.value='';notify('复核已保存，原评分保留在历史记录中')})}
async function importDataset(){await action(async()=>{const d=await api('/datasets/import','POST',{project_id:projectId.value,name:importName.value,jsonl:importText.value});modal.value='';await reload();selectedDataset.value=d.id;notify('已导入草稿，请审核后发布')})}
async function chooseFile(event:Event){const file=(event.target as HTMLInputElement).files?.[0];if(file){if(file.size>500000){error.value='文件不能超过 500 KB';return}importText.value=await file.text();if(!importName.value)importName.value=file.name.replace('.jsonl','')}}
async function saveCases(saved:R){selectedDataset.value=saved.id;modal.value='';editing.value=null;await action(reload);notify('草稿已保存')}
async function forkDataset(){await action(async()=>{const draft=await api('/datasets/'+dataset.value!.id+'/fork','POST');await reload();selectedDataset.value=draft.id;editing.value=JSON.parse(JSON.stringify(draft));modal.value='editor';notify('已复制为新草稿，原版本保持不变')})}
async function useTemplate(){await action(async()=>{const draft=await api('/datasets/import','POST',{project_id:projectId.value,name:'业务问题集 · 模板草稿',source:'页面模板示例，请按实际业务修改',jsonl:datasetTemplate.map(c=>JSON.stringify(c)).join('\n')});await reload();selectedDataset.value=draft.id;editing.value=JSON.parse(JSON.stringify(draft));modal.value='editor'})}
async function publishDataset(){await action(async()=>{await api('/datasets/'+dataset.value!.id+'/publish','POST');await reload();notify('问题集已发布，内容版本已冻结')})}
async function createReport(){await action(async()=>{const r=await api('/reports','POST',{baseline_run_id:baseline.value,candidate_run_id:candidate.value,mode:reportMode.value});await reload();await preview(r.id);notify('报告已保存，后续改判不会改变此快照')})}
async function preview(id:string){if(reportUrl.value)URL.revokeObjectURL(reportUrl.value);const html=await api('/reports/'+id+'/html');reportUrl.value=URL.createObjectURL(new Blob([html],{type:'text/html'}));modal.value='report'}
async function downloadReport(id:string){await action(async()=>download(await api('/reports/'+id+'/html'),`AgentLens-${id}.html`))}
async function settings(){if(!canLeavePolicy())return;page.value='settings';audit.value=[];if(role.value==='ADMIN')audit.value=await api('/audit?project_id='+projectId.value)}
async function removeMember(name:string){await action(async()=>{await api('/projects/'+projectId.value+'/members/'+encodeURIComponent(name),'DELETE');user.value=await api('/me');await settings();notify('成员已移除')})}
async function saveMember(){await action(async()=>{await api('/projects/'+projectId.value+'/members','POST',{username:memberName.value,role:memberRole.value});user.value=await api('/me');await settings();notify('项目成员权限已更新')})}
async function addProject(){await action(async()=>{const p=await api('/projects','POST',{name:newProjectName.value});user.value=await api('/me');projectId.value=p.id;page.value='overview';await changeProject()})}
let timer:ReturnType<typeof setInterval>|undefined
onMounted(async()=>{
  window.addEventListener('session-expired',sessionExpired)
  try{await authenticated(await api('/me'))}catch(e){if(!(e instanceof ApiError&&e.status===401))error.value='连接服务失败，请刷新重试。'}finally{booting.value=false}
  timer=setInterval(async()=>{
    if(!user.value||busy.value||polling)return
    polling=true
    const generation=identityGeneration
    try{
      const account=await api('/me');if(generation!==identityGeneration)return
      if(account.username!==user.value?.username){await authenticated(account);return}
      user.value=account
      const nextProject=account.projects.some((p:R)=>p.id===projectId.value)?projectId.value:account.projects[0]?.id||''
      if(nextProject!==projectId.value){
        projectId.value=nextProject;await changeProject()
      }
      await reload()
      const id=selectedRun.value?.id
      if(id&&['RUNNING','QUEUED'].includes(selectedRun.value!.status)){
        const updated=await api('/runs/'+id);if(generation===identityGeneration&&selectedRun.value?.id===id)selectedRun.value=updated
      }
    }catch{/* Session expiry is handled centrally; keep data during a transient connection loss. */}finally{polling=false}
  },2000)
})
onUnmounted(()=>{window.removeEventListener('session-expired',sessionExpired);if(timer)clearInterval(timer);if(reportUrl.value)URL.revokeObjectURL(reportUrl.value)})
</script>

<template>
  <div v-if="booting" class="session-loading" role="status">正在恢复登录状态…</div>
  <div v-else-if="!user" class="login-shell">
    <div class="login-story"><div class="brand"><div class="brand-symbol"><Activity :size="25"/></div><span>AgentLens<span class="brand-dot">.</span></span></div><div class="login-copy"><span class="eyebrow">EVALUATE. OBSERVE. IMPROVE.</span><h1>让每一次 Agent 迭代，<br>都有据可循。</h1><p>从业务问题到运行链路，从版本变化到验收报告。<br>用可复查的证据，连接研发与业务。</p><div class="login-trace"><div><Database :size="20"/>业务问题集 <CheckCircle2 :size="18"/></div><span></span><div><FlaskConical :size="20"/>A / B 评测 <Activity :size="18"/></div><span></span><div><FileText :size="20"/>验收报告 <ArrowRight :size="18"/></div></div></div><small>AI Agent 评测与可观测性平台 · Demo 0.1</small></div>
    <AccountAccess :message="error" @authenticated="authenticated"/>
  </div>
  <div v-else class="app-shell">
    <aside class="sidebar">
      <div class="brand"><div class="brand-symbol"><Activity :size="24"/></div><span>AgentLens<span class="brand-dot">.</span></span></div>
      <div class="workspace-label">WORKSPACE</div><div class="workspace-box"><div class="workspace-avatar">星</div><div><strong>Agent 评测工作台</strong><small>开发与业务协作空间</small></div><ChevronDown :size="15"/></div>
      <div class="nav-label">项目工作台</div><nav v-if="projectId"><button v-for="item in nav" :key="item.id" :aria-label="item.label" :title="item.label" :class="{active:page===item.id}" @click="go(item.id)"><component :is="item.icon" :size="19"/><span>{{item.label}}</span><span v-if="item.id==='runs'&&activeRuns" class="nav-count">{{activeRuns}}</span></button></nav>
      <div class="sidebar-bottom"><div class="local-status"><span class="live-dot"></span>本地部署<span>v0.1</span></div><button class="side-setting" title="项目与权限" @click="action(settings)"><Settings2 :size="18"/><span>项目与权限</span></button><button v-if="user.system_role==='ADMIN'" class="side-setting" title="账号管理" @click="go('accounts')"><ShieldCheck :size="18"/><span>账号管理</span></button><button class="side-setting" title="修改密码" @click="openPassword"><Settings2 :size="18"/><span>修改密码</span></button><div class="profile"><div class="avatar">{{user.username.slice(0,1).toUpperCase()}}</div><div><strong>{{user.username}}</strong><small>{{({ADMIN:'管理员',DEVELOPER:'开发者',REVIEWER:'评审者',VIEWER:'查看者'} as R)[role]}}</small></div><button title="退出登录" class="icon-button" @click="logout"><LogOut :size="17"/></button></div></div>
    </aside>
    <div class="main-shell">
      <header class="topbar"><div class="breadcrumb">工作空间<ChevronRight :size="14"/><select aria-label="选择项目" :value="projectId" @change="selectProject"><option v-for="p in user.projects" :value="p.id" :key="p.id">{{p.name}}</option></select><ChevronRight :size="14"/><strong>{{titles[page]}}</strong></div><div class="top-actions"><span class="pill outline"><span class="live-dot"></span>本地服务</span><button class="icon-button" title="使用说明" @click="modal='help'"><CircleHelp :size="19"/></button><button class="icon-button" title="刷新数据" @click="action(reload)"><RefreshCw :size="18"/></button></div></header>
      <main>
        <FailureCaseLibrary v-if="page==='failure-cases'&&projectId" :key="projectId" :project-id="projectId" :can-edit="canImport" :can-run="canRun" :agents="agents" :initial-case-id="initialCaseId" v-model:analytics-view="analyticsView" @opened="initialCaseId=''"/>
        <section v-if="!projectId&&page!=='accounts'&&page!=='settings'" class="panel empty-state"><Layers3 :size="40"/><h1>创建你的第一个项目</h1><p>你的账号已准备好。创建项目开始评测，或将账号告知项目管理员，由对方添加你为成员。</p><button class="button primary" @click="modal='project'"><Plus :size="17"/>创建项目</button></section>
        <template v-if="page==='accounts'&&user.system_role==='ADMIN'"><div class="page-heading"><div><div class="eyebrow">ACCOUNT MANAGEMENT</div><h1>账号管理</h1><p>平台账号与项目角色分别管理。</p></div></div><AccountManagement/></template>
        <div v-if="error" class="error-box global-error"><span>{{error}}</span><button class="icon-button" @click="error=''" aria-label="关闭错误"><X :size="18"/></button></div>
        <template v-if="page==='overview'&&projectId">
          <div class="page-heading"><div><div class="eyebrow">PROJECT OVERVIEW</div><h1>每一次迭代，都看得见。</h1><p>跟踪 Agent 质量、定位业务退化，让版本上线更有把握。</p></div><button v-if="canRun" class="button primary" @click="newRun"><Plus :size="18"/>新建评测</button></div>
          <div v-if="datasets.some(d=>d.id==='dataset-demo-v1')" class="demo-banner"><div class="banner-icon"><Sparkles :size="22"/></div><div><strong>从一次完整的版本对比开始</strong><p>25 条模拟业务问题 · 2 个 Agent 版本 · 可复查的评分与链路 · 离线验收报告</p></div><button v-if="canRun" class="button dark" :disabled="busy" @click="demo"><Play :size="15"/>运行 A/B 演示<ArrowRight :size="16"/></button><span class="banner-tag">MOCK 模拟</span></div>
          <PromptExperiment v-if="projectId==='project-demo'&&datasets.some(d=>d.id==='dataset-demo-v1')" :key="projectId+role" :project="projectId" :role="role" :runs="runs" :agents="agents" @saved="agentSaved" @refresh="action(reload)" @run="id=>action(()=>openRun(id))" @compare="showExperiment"/>
          <div class="stat-grid"><div class="stat-card"><div class="stat-label">最近批次通过率<CheckCircle2 :size="18"/></div><strong>{{pct(metrics?.pass_rate)}}</strong><small>已判定 {{(metrics?.pass||0)+(metrics?.fail||0)}} / {{metrics?.total||0}} 条</small></div><div class="stat-card"><div class="stat-label">判定覆盖率<BarChart3 :size="18"/></div><strong>{{pct(metrics?.coverage)}}</strong><small>未知与待评独立记录</small><div class="mini-progress"><i :style="{width:(metrics?.coverage||0)*100+'%'}"></i></div></div><div class="stat-card"><div class="stat-label">请求耗时 P95<Clock3 :size="18"/></div><strong>{{ms(metrics?.p95_ms)}}</strong><small>成功请求 · {{metrics?.latency_samples||0}} 个样本</small><div class="tiny-label">NEAREST-RANK</div></div><div class="stat-card"><div class="stat-label">已知调用成本<Zap :size="18"/></div><strong class="cost-number">{{money(metrics?.known_cost,runs[0]?.manifest?.currency)}}</strong><small>成本覆盖率 {{pct(metrics?.cost_coverage)}}</small><div class="tiny-label">按快照单价计费</div></div></div>
          <div class="overview-grid"><section class="panel"><div class="panel-heading"><div><h2>最近评测批次<span class="count">{{runs.length}}</span></h2><p>每个批次固定问题集与 Agent 配置快照</p></div><button class="text-button" @click="go('runs')">查看全部<ArrowRight :size="15"/></button></div><div v-if="!runs.length" class="empty-state"><FlaskConical :size="38"/><h3>准备好第一次评测了吗？</h3><p>{{datasets.some(d=>d.id==='dataset-demo-v1')?'预置问题集与 A/B 配置已就绪，点击上方运行演示。':'请先导入问题集并配置 Agent，再创建评测批次。'}}</p></div><div v-else class="table-wrap"><table><thead><tr><th>批次 / 版本</th><th>状态</th><th>通过率</th><th>时间</th><th></th></tr></thead><tbody><tr v-for="r in runs.slice(0,5)" :key="r.id" @click="action(()=>openRun(r.id))" class="clickable"><td><strong>{{r.name}}</strong><small class="cell-sub">{{agentSource(r.manifest?.source)}} · {{r.id}}</small></td><td><span class="pill" :class="stateClass(r.status)">{{statuses[r.status]}}</span></td><td>{{pct(r.metrics.pass_rate)}}</td><td class="muted">{{time(r.created_at)}}</td><td><ChevronRight :size="16"/></td></tr></tbody></table></div></section><section class="panel workflow-panel"><div class="panel-heading"><div><h2>从评测到验收</h2><p>保持一条清晰的证据链</p></div><Network :size="21"/></div><div class="workflow"><button @click="go('datasets')"><span>01</span><div><strong>维护业务问题集</strong><small>{{datasets.length}} 个数据集 · 发布后版本冻结</small></div><ChevronRight :size="16"/></button><button @click="go('runs')"><span>02</span><div><strong>执行与复核</strong><small>业务规则评分，保留人工审核记录</small></div><ChevronRight :size="16"/></button><button @click="go('compare')"><span>03</span><div><strong>比较版本变化</strong><small>改善与退化，一起呈现</small></div><ChevronRight :size="16"/></button><button @click="go('reports')"><span>04</span><div><strong>形成验收报告</strong><small>单文件 HTML，可离线复查</small></div><ChevronRight :size="16"/></button></div><div class="subtle-note"><ShieldCheck :size="17"/>数据缺失会标为未知，不默认计零。</div></section></div>
          <div class="bottom-note"><span><span class="live-dot"></span>数据由本地服务提供 · 每 2 秒刷新</span><span>模拟演示不代表真实企业试点成果</span></div>
        </template>

        <template v-if="page==='datasets'&&projectId">
          <div class="page-heading"><div><div class="eyebrow">DATASETS</div><h1>让业务标准成为评测依据</h1><p>问题、检查点与参考证据一起版本化，确保每次比较有共同基准。</p></div><div v-if="canImport" class="button-group"><button class="button secondary" :disabled="busy" @click="useTemplate">用模板新建</button><button class="button primary" @click="modal='import';importName='';importText=''"><Upload :size="17"/>导入问题集</button></div></div>
          <div class="dataset-layout"><section class="panel dataset-list"><div class="panel-heading"><h2>数据集 <span class="count">{{datasets.length}}</span></h2></div><button v-for="d in datasets" :key="d.id" :class="{selected:dataset?.id===d.id}" @click="selectedDataset=d.id"><div class="dataset-icon"><Database :size="21"/></div><strong>{{d.name}}</strong><small>{{d.cases.length}} 条问题 · {{time(d.created_at)}}</small><span class="pill" :class="stateClass(d.status)">{{statuses[d.status]}}</span></button><div v-if="!datasets.length" class="empty-state">暂无数据集，请导入 JSONL。</div></section><section v-if="dataset" class="panel"><div class="panel-heading"><div><h2>{{dataset.name}}</h2><p>{{dataset.source}}</p></div><div class="button-group"><button class="button secondary" @click="download(dataset.cases.map((c:R)=>JSON.stringify(c)).join('\n'),dataset.id+'.jsonl','application/x-ndjson')"><Download :size="16"/>JSONL</button><button v-if="canImport" class="button secondary" :disabled="busy" @click="editing=JSON.parse(JSON.stringify(dataset));modal='editor';error=''">{{dataset.status==='DRAFT'?'编辑':'查看规则'}}</button><button v-if="dataset.status==='PUBLISHED'&&canImport" class="button secondary" :disabled="busy" @click="forkDataset">复制为新草稿</button><button v-if="dataset.status==='DRAFT'&&canImport" class="button primary" :disabled="busy" @click="publishDataset">审核并发布</button></div></div><div class="version-strip"><ShieldCheck :size="16"/><span>{{dataset.status==='PUBLISHED'?'已发布版本 · 内容不可原地修改':'草稿 · 发布前请核查问题和规则'}}</span><code>{{dataset.content_hash?.slice(0,20)||'尚未生成内容 hash'}}</code></div><div class="table-wrap"><table><thead><tr><th>案例 / 问题</th><th>场景</th><th>业务检查点</th></tr></thead><tbody><tr v-for="c in dataset.cases" :key="c.case_id"><td><small class="mono">{{c.case_id}}</small><div>{{c.input}}</div><small class="cell-sub">依据：{{c.evidence?.join('、')||'未提供'}}</small></td><td><span class="pill neutral">{{c.tags?.[0]||'未分类'}}</span></td><td><span v-if="c.checks?.manual" class="pill warning">人工审核</span><span v-else class="muted">{{c.checks?.contains?.join(' / ')||'无文本规则'}}<small v-if="c.checks?.tool" class="cell-sub">工具：{{c.checks.tool}}</small></span></td></tr></tbody></table></div></section></div>
        </template>

        <AgentConnections v-if="page==='agents'&&projectId" :key="projectId" :project-id="projectId" :role="role" :agents="agents" @saved="agentSaved"/>

        <template v-if="page==='runs'&&projectId">
          <div class="page-heading"><div><div class="eyebrow">EVALUATION RUNS</div><h1>{{selectedRun?selectedRun.name:'每一次运行，都保留证据'}}</h1><p>{{selectedRun?selectedRun.id:'后台执行不受页面关闭影响，结果与评分历史持续保存。'}}</p></div><div class="button-group"><button v-if="selectedRun" class="button secondary" @click="selectedRun=null">返回列表</button><button v-if="canRun" class="button primary" @click="newRun"><Plus :size="17"/>新建评测</button></div></div>
          <section v-if="!selectedRun" class="panel"><div class="panel-heading"><h2>全部批次 <span class="count">{{runs.length}}</span></h2><span class="muted">{{activeRuns}} 个正在执行</span></div><div v-if="!runs.length" class="empty-state"><FlaskConical :size="38"/><h3>暂无评测批次</h3><p>使用已发布的问题集创建第一次评测。</p><button v-if="canRun" class="button primary" @click="demo">运行 A/B 演示</button></div><div v-else class="table-wrap"><table><thead><tr><th>批次</th><th>状态 / 进度</th><th>通过率</th><th>判定覆盖率</th><th>P95</th><th>创建时间</th></tr></thead><tbody><tr v-for="r in runs" :key="r.id" class="clickable" @click="action(()=>openRun(r.id))"><td><strong>{{r.name}}</strong><small class="cell-sub">{{agentSource(r.manifest?.source)}} · {{r.id}}</small></td><td><span class="pill" :class="stateClass(r.status)">{{statuses[r.status]}}</span><small class="cell-sub">{{r.metrics.done}} / {{r.metrics.total}} 条</small></td><td>{{pct(r.metrics.pass_rate)}}</td><td>{{pct(r.metrics.coverage)}}</td><td>{{ms(r.metrics.p95_ms)}}</td><td class="muted">{{time(r.created_at)}}</td></tr></tbody></table></div></section>
          <template v-else><div class="run-status panel"><span class="pill" :class="stateClass(selectedRun.status)">{{statuses[selectedRun.status]}}</span><span>已处理 {{selectedRun.metrics.done}} / {{selectedRun.metrics.total}}</span><div class="progress"><i :style="{width:selectedRun.metrics.done/selectedRun.metrics.total*100+'%'}"></i></div><span class="muted">请求 {{selectedRun.request_count}} / {{selectedRun.max_requests}}</span><button v-if="canRun&&['RUNNING','QUEUED'].includes(selectedRun.status)" class="button secondary" :disabled="busy||selectedRun.cancel_requested" @click="cancelRun">{{selectedRun.cancel_requested?'正在取消':'取消运行'}}</button></div>
          <RunStatusGuide :status="selectedRun.status" :request-count="selectedRun.request_count" :max-requests="selectedRun.max_requests" :cancel-requested="selectedRun.cancel_requested" />
          <div class="stat-grid compact"><div class="stat-card"><div class="stat-label">已判定通过率</div><strong>{{pct(selectedRun.metrics.pass_rate)}}</strong><small>通过 {{selectedRun.metrics.pass}} · 失败 {{selectedRun.metrics.fail}}</small></div><div class="stat-card"><div class="stat-label">判定覆盖率</div><strong>{{pct(selectedRun.metrics.coverage)}}</strong><small>未知 {{selectedRun.metrics.unknown}} · 待评 {{selectedRun.metrics.pending}}</small></div><div class="stat-card"><div class="stat-label">执行异常</div><strong>{{selectedRun.metrics.call_errors}}</strong><small>与业务失败分别统计</small></div><div class="stat-card"><div class="stat-label">已知调用成本</div><strong class="cost-number">{{money(selectedRun.metrics.known_cost,selectedRun.manifest?.currency)}}</strong><small>覆盖率 {{pct(selectedRun.metrics.cost_coverage)}}</small></div></div><section class="panel"><div class="panel-heading"><h2>案例结果</h2><div class="search-input"><Search :size="16"/><input v-model="search" placeholder="搜索问题或案例编号"/></div></div><div class="table-wrap"><table><thead><tr><th>案例</th><th>执行状态</th><th>业务判定</th><th>评分理由</th><th>总耗时</th><th>操作</th></tr></thead><tbody><tr v-for="r in resultRows" :key="r.id" class="clickable" @click="action(()=>openDetail(r))"><td><small class="mono">{{r.case_id}}</small><div>{{r.case.input}}</div></td><td><span class="pill" :class="stateClass(r.status)">{{statuses[r.status]}}</span></td><td><span class="pill" :class="scoreClass(r)">{{scoreText(r)}}</span></td><td class="reason-cell">{{r.score.reason}}</td><td class="nowrap">{{ms(r.duration_ms)}}</td><td><div class="button-group"><CollectFailure v-if="canImport" :result="r" :collecting="collectingResult" :case-id="collectedResults.get(r.id)" @collect="collectFailure" @view="viewCollected"/><ChevronRight :size="16"/></div></td></tr></tbody></table></div></section><details class="manifest-details"><summary>查看运行配置与版本 manifest</summary><RunAgentSnapshot v-if="role==='ADMIN' && selectedRun.agent_id" :key="selectedRun.agent_id" :id="selectedRun.agent_id"/><pre>{{JSON.stringify(selectedRun.manifest,null,2)}}</pre></details></template>
        </template>

        <template v-if="page==='compare'&&projectId">
          <div class="page-heading"><div><div class="eyebrow">VERSION COMPARISON</div><h1>看清进步，也看见退化</h1><p>同一问题集、同一评分版本，按案例配对比较每次变化。</p></div><button v-if="compare" class="button primary" @click="go('reports')"><FileText :size="17"/>生成验收报告</button></div><div class="panel comparison-picker"><label><span class="version-letter">A</span><div>基线版本<select v-model="baseline"><option value="">选择已完成批次</option><option v-for="r in finished" :value="r.id">{{r.name}} · {{time(r.created_at)}}</option></select></div></label><GitCompareArrows :size="23"/><label><span class="version-letter candidate">B</span><div>候选版本<select v-model="candidate"><option value="">选择已完成批次</option><option v-for="r in finished" :value="r.id">{{r.name}} · {{time(r.created_at)}}</option></select></div></label><button class="button primary" :disabled="!baseline||!candidate||busy" @click="action(loadComparison)">开始对比</button></div>
          <ReleaseGate ref="releaseGate" :key="[projectId,role].join('/')" :datasets="datasets" :agents="agents" :runs="runs" :project="projectId" :baseline="baseline" :candidate="candidate" :role="role" :revision="reviewRevision" @open="r=>action(()=>openDetail(r))" @refresh="action(reload)" @supplement="supplement" @select="showExperiment"/>
          <div v-if="!compare" class="panel empty-state"><GitCompareArrows :size="40"/><h3>选择两个批次，查看版本变化</h3><p>更换数据集或评分版本时，系统会阻止生成正式差值。</p></div>
          <template v-else><div class="comparison-summary"><div class="panel quality-shift"><div class="stat-label">配对样本通过率 <span class="pill neutral">{{compare.paired}} 条共同判定</span></div><div class="shift-values"><div><small>基线 A</small><strong>{{pct(compare.baseline_paired_rate)}}</strong></div><ArrowRight :size="24"/><div><small>候选 B</small><strong>{{pct(compare.candidate_paired_rate)}}</strong></div><span class="delta" :class="compare.delta>=0?'positive':'negative'">{{compare.delta==null?'暂无可比样本':`${compare.delta>=0?'+':''}${(compare.delta*100).toFixed(1)} pp`}}</span></div><p>完整样本判定覆盖率：A {{pct(compare.baseline_metrics.coverage)}} / B {{pct(compare.candidate_metrics.coverage)}}</p></div><div class="panel change-card"><ArrowUpRight class="green" :size="22"/><strong>{{compare.improved}}</strong><span>改善案例</span></div><div class="panel change-card"><ArrowDownRight class="red" :size="22"/><strong>{{compare.regressed}}</strong><span>退化案例</span></div><div class="panel change-card"><CircleHelp class="amber" :size="22"/><strong>{{compare.incomparable}}</strong><span>无法比较</span></div></div><ComparisonMetrics :comparison="compare"/><section class="panel"><div class="panel-heading"><div><h2>按业务标签查看退化</h2><p>多标签用例分别计入每个标签；通过率只统计双方均已判定的配对用例。</p></div></div><div class="table-wrap"><table aria-label="标签退化统计"><thead><tr><th>标签</th><th>用例数</th><th>退化</th><th>改善</th><th>基线通过率</th><th>候选通过率</th></tr></thead><tbody><tr v-for="t in compare.tags || []" :key="t.tag" :class="{danger:t.regressed>0}" :style="t.regressed>0?{backgroundColor:'#fff1f2'}:{}"><td>{{t.tag}}</td><td>{{t.total ?? 0}}</td><td><span class="pill" :class="t.regressed>0?'danger':'neutral'">{{t.regressed ?? 0}}</span></td><td>{{t.improved ?? 0}}</td><td>{{pct(t.baseline_pass_rate)}}</td><td>{{pct(t.candidate_pass_rate)}}</td></tr><tr v-if="!compare.tags?.length"><td colspan="6" class="muted">暂无标签统计</td></tr></tbody></table></div></section><section class="panel"><div class="panel-heading"><div class="tabs" style="flex-wrap:wrap"><button v-for="[id,label] in [['ALL','全部案例'],['REGRESSED','退化'],['IMPROVED','改善'],['UNCHANGED','维持'],['BOTH_PASS','持续通过'],['BOTH_FAIL','持续失败'],['INCOMPARABLE','不可比']]" :class="{active:filter===id}" @click="filter=id!">{{label}}</button></div><div class="search-input"><Search :size="16"/><input v-model="search" placeholder="搜索案例"/></div></div><div class="table-wrap"><table><thead><tr><th>业务问题</th><th>变化</th><th>基线 A</th><th>候选 B</th><th v-if="filter==='REGRESSED'">退化原因</th><th>查看证据</th></tr></thead><tbody><tr v-for="r in compareRows" :key="r.case_id"><td><small class="mono">{{r.case_id}}</small><div>{{r.input}}</div></td><td><span class="pill" :class="stateClass(r.change)">{{statuses[r.change]}}</span><small v-if="r.warnings?.length" class="cell-sub warning-text">{{r.warnings.join("、")}}</small></td><td><span class="score-dot" :class="scoreClass(r.baseline)"></span>{{scoreText(r.baseline)}}</td><td><span class="score-dot" :class="scoreClass(r.candidate)"></span>{{scoreText(r.candidate)}}</td><td v-if="filter==='REGRESSED'">{{r.regression_cause || '未提供退化原因'}}</td><td class="button-group"><button class="text-button" @click="comparisonRow=r;modal='compare-detail'">并排对照</button><CollectFailure v-if="canImport&&r.change==='REGRESSED'&&r.candidate" :result="r.candidate" :collecting="collectingResult" :case-id="collectedResults.get(r.candidate.id)" @collect="collectFailure" @view="viewCollected"/></td></tr></tbody></table></div></section></template>
        </template>

        <template v-if="page==='reports'&&projectId">
          <div class="page-heading"><div><div class="eyebrow">ACCEPTANCE REPORTS</div><h1>把评测结果，交付为可信报告</h1><p>固定版本、样本与评分历史，生成可以离线打开的验收材料。</p></div></div><section class="panel report-create"><div class="report-illustration"><FileText :size="50"/><span>HTML</span></div><div><h2>生成一份版本验收报告</h2><p>包含配对比较、改善与退化案例、覆盖率、已知成本及版本限制。</p><div class="report-controls"><label>基线批次<select v-model="baseline"><option value="">选择基线</option><option v-for="r in finished" :value="r.id">{{r.name}}</option></select></label><label>候选批次<select v-model="candidate"><option value="">选择候选</option><option v-for="r in finished" :value="r.id">{{r.name}}</option></select></label><label>内容范围<select v-model="reportMode"><option value="redacted">脱敏演示 · 隐藏全部业务文本</option><option value="internal">内部完整 · 含问题、回答和依据</option></select></label></div><button class="button primary" :disabled="!baseline||!candidate||busy" @click="createReport"><FileText :size="17"/>生成并预览</button></div></section><section class="panel"><div class="panel-heading"><h2>已保存报告 <span class="count">{{reports.length}}</span></h2><span class="muted">快照不会随评分修订而改变</span></div><div v-if="!reports.length" class="empty-state"><FileText :size="34"/><p>完成 A/B 评测后，即可生成第一份报告。</p></div><table v-else><thead><tr><th>报告</th><th>内容范围</th><th>生成时间</th><th>操作</th></tr></thead><tbody><tr v-for="r in [...reports].reverse()" :key="r.id"><td><strong>{{r.name}}</strong><small class="cell-sub">{{r.id}}</small></td><td><span class="pill neutral">{{r.mode==='redacted'?'脱敏演示':'内部完整'}}</span></td><td>{{time(r.created_at)}}</td><td><div class="button-group"><button class="text-button" @click="action(()=>preview(r.id))">预览</button><button class="text-button" @click="downloadReport(r.id)"><Download :size="15"/>下载 HTML</button></div></td></tr></tbody></table></section>
        </template>

        <template v-if="page==='settings'">
          <div class="page-heading"><div><div class="eyebrow">PROJECT SETTINGS</div><h1>项目与访问权限</h1><p>每一次数据访问均检查项目归属，关键操作留下审计记录。</p></div><button class="button primary" @click="modal='project'"><Plus :size="17"/>创建项目</button></div><section v-if="project" class="panel"><div class="panel-heading"><h2>{{project?.name}}</h2><span class="pill info">{{role}}</span></div><table><thead><tr><th>成员</th><th>项目角色</th><th v-if="role==='ADMIN'">操作</th></tr></thead><tbody><tr v-for="(r,name) in project?.members" :key="name"><td>{{name}}</td><td>{{r}}</td><td v-if="role==='ADMIN'"><button v-if="name!==user.username" class="text-button" :disabled="busy" @click="removeMember(String(name))">移除成员</button><span v-else>当前账号</span></td></tr></tbody></table><div v-if="role==='ADMIN'" class="member-form"><input v-model="memberName" aria-label="成员账号" placeholder="输入已注册的账号" maxlength="32"/><select v-model="memberRole" aria-label="项目角色"><option>ADMIN</option><option>DEVELOPER</option><option>REVIEWER</option><option>VIEWER</option></select><button class="button primary" :disabled="busy" @click="saveMember">保存成员权限</button></div></section><section v-if="role==='ADMIN'" class="panel"><div class="panel-heading"><h2>操作审计</h2></div><div class="table-wrap"><table><thead><tr><th>操作</th><th>操作者</th><th>对象</th><th>时间</th></tr></thead><tbody><tr v-for="a in audit.slice(0,50)" :key="a.id"><td>{{a.action}}</td><td>{{a.actor}}</td><td class="mono">{{a.target}}</td><td>{{time(a.created_at)}}</td></tr></tbody></table></div></section>
        </template>
      </main>
    </div>
  </div>
  <div v-if="toast" class="toast" role="status"><CheckCircle2 :size="19"/>{{toast}}</div>
  <div v-if="modal&&user" class="modal-overlay" @click.self="modal=''">
    <section class="modal" :class="{'detail-modal':modal==='detail'||modal==='compare-detail','report-modal':modal==='report'}" role="dialog" aria-modal="true" :aria-label="modal"><button class="modal-close icon-button" aria-label="关闭弹窗" @click="modal=''"><X :size="22"/></button>
      <div v-if="error" class="error-box">{{error}}</div>
      <template v-if="modal==='run'"><div class="eyebrow">NEW EVALUATION</div><h2>新建评测批次</h2><p>批次创建后，问题集与配置版本将固定。</p><form @submit.prevent="submitRun"><label>批次名称<input v-model="runForm.name" placeholder="例如：客服 v1.1 回归评测" required/></label><label>已发布问题集<select v-model="runForm.dataset_id" required><option v-for="d in datasets.filter(d=>d.status==='PUBLISHED')" :value="d.id">{{d.name}} · {{d.cases.length}} 条</option></select></label><label>Agent 配置<select v-model="runForm.agent_id" required><option v-for="a in agents" :value="a.id">{{a.name}} · v{{a.version}} · {{agentSource(a.adapter)}} · {{a.id}}</option></select></label><div class="form-row"><label>最大请求次数<input v-model.number="runForm.max_requests" type="number" min="1" max="2000" required/></label><label>额外重试次数<select v-model.number="runForm.max_retries"><option :value="0">0 · 不重试</option><option :value="1">1 · 仅幂等且可重试错误</option></select></label></div><div class="subtle-note"><CircleHelp :size="17"/>缺少 Token 时费用未知，以请求次数限制预算。</div><button class="button primary full" :disabled="busy"><Play :size="17"/>提交评测</button></form></template>
      <template v-if="modal==='compare-detail'&&comparisonRow"><CompareDetail :row="comparisonRow" :comparison="compare" :admin="role==='ADMIN'" @open="r=>action(()=>openDetail(r))"/></template>
      <template v-if="modal==='editor'&&editing"><DatasetEditor :key="editing.id" :dataset="editing" :readonly="editing.status!=='DRAFT'||!canImport" @saved="saveCases"/></template>
      <template v-if="modal==='import'"><div class="eyebrow">IMPORT DATASET</div><h2>导入业务问题集</h2><p>每行一个 JSON 对象，包含 case_id、input 和 checks。</p><form @submit.prevent="importDataset"><label>数据集名称<input v-model="importName" required placeholder="例如：售后客服验收集 v2"/></label><label class="file-zone"><Upload :size="24"/><span>选择 .jsonl 文件</span><input type="file" accept=".jsonl,.ndjson,.txt" @change="chooseFile"/></label><label>JSONL 内容<textarea v-model="importText" rows="10" required placeholder='{"case_id":"CASE-001","input":"如何退款？","checks":{"contains":["7天"]},"reference":"7天内申请退款"}'></textarea></label><button class="button primary full" :disabled="busy">校验并导入草稿</button></form></template>
      <template v-if="modal==='detail'&&detail"><button v-if="page==='compare'&&compare?.rows.some((r:R)=>r.case_id===detail?.case_id)" class="text-button" @click="comparisonRow=compare.rows.find((r:R)=>r.case_id===detail?.case_id);modal='compare-detail'">返回并排对照</button><div class="eyebrow">CASE EVIDENCE / {{detail.case_id}} · {{detail.id}}</div><h2>{{detail.case.input}}</h2><div class="detail-badges"><span class="pill" :class="scoreClass(detail)">{{scoreText(detail)}}</span><span class="pill" :class="stateClass(detail.status)">{{statuses[detail.status]}}</span><span class="pill neutral">{{agentSource(detail.source)}}</span><span class="muted">{{ms(detail.duration_ms)}}</span><CollectFailure v-if="canImport" :result="detail" :collecting="collectingResult" :case-id="collectedResults.get(detail.id)" @collect="collectFailure" @view="viewCollected"/></div><div class="detail-grid"><div><h3>Agent 回答</h3><div class="answer-box">{{detail.output||'未取得回答'}}<small v-if="detail.error_code" class="cell-sub">错误码：{{detail.error_code}} {{detail.advice}}</small><small v-if="detail.truncated" class="cell-sub warning-text">回答已截断</small><small v-if="detail.requested_model" class="cell-sub">请求模型 {{detail.requested_model}} · 返回模型 {{detail.returned_model??'未知'}} · 结束原因 {{detail.finish_reason??'未知'}}</small><small v-if="detail.retrieval_count!=null" class="cell-sub">检索 {{detail.retrieval_count}} 条 · 知识库 {{detail.retrieval_dataset_ids?.join('、') || '未提供标识'}}</small><small v-if="detail.poll_count!=null" class="cell-sub">状态轮询 {{detail.poll_count}} 次</small><small class="cell-sub">部署版本 {{detail.actual_version??'未核实'}}</small></div><h3>参考答案与业务证据</h3><div class="reference-box">{{detail.case.reference||'未提供参考答案'}}<small class="cell-sub">{{detail.case.evidence?.join('、')||'未提供证据'}}</small></div><h3>评分依据</h3><p>{{detail.score.reason}}</p><small class="muted">{{detail.score.source==='HUMAN'?'人工复核 · '+detail.score.reviewer:'确定性业务规则'}} · {{detail.score.evaluator_version}}</small><details><summary>查看检查点与历史记录</summary><pre>{{JSON.stringify(detail.case.checks,null,2)}}</pre><div v-for="s in detail.score_history" class="history-item"><strong>{{s.state}} · {{s.passed==null?'未知':s.passed?'通过':'失败'}}</strong><p>{{s.reason}}</p><small>{{s.created_at}}</small></div></details></div><div><h3><Network :size="18"/>执行链路 <span class="pill neutral">{{detail.trace?.length||0}} 步骤</span></h3><ServiceEvidence v-if="detail.template===`CUSTOMER_SERVICE_V1`" :result="detail"/><div v-else-if="detail.trace?.length" class="trace-list"><div v-for="s in detail.trace" :key="s.span_id" class="trace-step" :class="{nested:s.parent_span_id}"><span class="trace-icon"><component :is="s.type==='retrieval'?Search:s.type==='tool'?Settings2:s.type==='model'?Sparkles:Box" :size="15"/></span><div><strong>{{s.name}}</strong><small>{{s.type}} · {{ms(s.duration_ms)}}</small><code v-if="s.args">{{JSON.stringify(s.args)}}</code></div><span class="trace-bar" :style="{width:Math.max(8,Math.min(70,s.duration_ms/(detail.duration_ms||1)*70))+'px'}"></span></div><p v-if="!detail.trace_complete" class="warning-text">链路不完整，缺失父步骤或观测数据。</p></div><div v-else class="no-trace"><Network :size="30"/><strong>无内部观测数据</strong><p>保留输入输出与总耗时，不推断隐藏步骤。</p></div><h3>Token 与尝试</h3><div class="usage-row"><div><small>输入 Token</small><strong>{{detail.usage?.input_tokens??'未知'}}</strong></div><div><small>输出 Token</small><strong>{{detail.usage?.output_tokens??'未知'}}</strong></div><div><small>请求次数</small><strong>{{detail.attempts.length}}</strong></div></div><details><summary>查看调用尝试</summary><pre>{{JSON.stringify(detail.attempts,null,2)}}</pre></details></div></div><form v-if="canReview&&detail.status==='SUCCEEDED'" class="review-form" @submit.prevent="submitReview"><h3><ShieldCheck :size="18"/>人工复核</h3><div class="form-row"><label>判定<select v-model="reviewVerdict"><option value="PASS">通过</option><option value="FAIL">失败</option><option value="UNKNOWN">无法判断</option></select></label><label class="grow">复核理由<input v-model="reviewReason" required placeholder="请写明业务依据或争议原因"/></label><button class="button primary" :disabled="busy">保存复核</button></div><small>修订以新记录追加，原评分及已导出报告保持不变。</small></form></template>
      <template v-if="modal==='report'"><h2>离线报告预览</h2><p>报告已保存。可关闭预览后从报告列表下载。</p><iframe :src="reportUrl" sandbox="" title="验收报告预览"></iframe></template>
      <template v-if="modal==='password'"><h2>修改密码</h2><p>修改后所有浏览器的登录都会失效，请使用新密码重新登录。</p><form @submit.prevent="changePassword"><label>原密码<input v-model="oldPassword" type="password" autocomplete="current-password" required/></label><label>新密码<input v-model="newPassword" type="password" autocomplete="new-password" minlength="8" maxlength="64" required/></label><label>确认新密码<input v-model="confirmPassword" type="password" autocomplete="new-password" minlength="8" maxlength="64" required/></label><div v-if="error" class="error-box">{{error}}</div><button class="button primary full" :disabled="busy">保存新密码</button></form></template>
      <template v-if="modal==='project'"><h2>创建项目</h2><form @submit.prevent="addProject"><label>项目名称<input v-model="newProjectName" required/></label><button class="button primary full" :disabled="busy">创建</button></form></template>
      <template v-if="modal==='help'"><h2>3 分钟开始一次评测</h2><ol class="help-list"><li>在项目概览点击“运行 A/B 演示”。</li><li>等待两个批次结束，查看案例的业务判定与异常。</li><li>进入版本对比，选择基线 A 和候选 B。</li><li>筛选“退化”，打开 B 详情查看回答、规则与步骤。</li><li>由管理员或评审者填写人工复核理由。</li><li>生成验收报告，选择脱敏范围并下载 HTML。</li></ol><div class="info-callout">预置样本、Agent 和价格均为模拟数据。真实企业接入需配置服务器允许列表与环境变量密钥。</div></template>
    </section>
  </div>
</template>
