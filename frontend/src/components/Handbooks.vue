<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, type RecordData as R } from '../api'
const props = defineProps<{projectId:string}>()
const books = ref<R[]>([]), active = ref<R>()
const busy = ref(false), error = ref(''), editing = ref(false)
const name = ref(''), content = ref(''), parent = ref('')
async function perform(job:()=>Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await job() } catch(e) { error.value = (e as Error).message }
  finally { busy.value = false }
}
function list() {
  perform(async () => {
    books.value = (await api('/handbooks?project_id='+props.projectId)).reverse()
    active.value = undefined
    editing.value = false
  })
}
onMounted(list)
function start(source?:R) {
  name.value = source?.name || ''
  content.value = source?.content || ''
  parent.value = source?.id || ''
  editing.value = true
  error.value = ''
}
function view(id:string) {
  perform(async () => { active.value = await api('/handbooks/'+id) })
}
function importText(event:Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  input.value = ''
  perform(async () => {
    if (file.size > 40000) throw Error('文件过大，请导入短文本')
    const raw = new TextDecoder('utf-8',{fatal:true}).decode(await file.arrayBuffer())
    if (raw.length>10000) throw Error('请将文本缩短到 10000 字以内')
    content.value = raw
    if (!name.value) name.value = file.name.slice(0,100)
  })
}
function publish() {
  perform(async () => {
    active.value = await api('/handbooks','POST',{project_id:props.projectId,name:name.value,content:content.value,
      parent_id:parent.value || undefined})
    editing.value = false
  })
}
</script>
<template>
  <div class="eyebrow">KNOWLEDGE BASE</div><h2>业务手册</h2>
  <p>仅发布获准发送给本机模型的短文本。每次修订都会保留原版，已保存的 Agent 需发布新版本才能改用新手册。</p>
  <form v-if="editing" @submit.prevent="publish">
    <label>手册名称<input v-model.trim="name" required maxlength="100"/></label>
    <label>导入 UTF-8 短文本<input type="file" accept=".txt,.md,text/plain" :disabled="busy" @change="importText"/></label>
    <label>手册正文<textarea rows="6" required maxlength="10000" v-model="content" :disabled="busy"/></label>
    <strong>发布预览 · {{content.length}} 字</strong><pre>{{content || '尚未录入内容'}}</pre>
    <button class="button primary" :disabled="busy || !content.trim()">发布手册</button>
  </form>
  <template v-else-if="active">
    <h3>{{active.name}} · v{{active.version}} · 已发布</h3>
    <pre>{{active.content}}</pre>
    <p>{{active.id}} · {{active.created_by}} · {{new Date(active.created_at).toLocaleString()}}<br>SHA-256 · {{active.content_hash}}</p>
    <button v-if="!books.some(b=>b.series_id===active?.series_id && b.version>active?.version)" class="button primary" @click="start(active)">复制修订</button>
    <p v-else>这是历史版本，请从最新版复制修订。</p>
  </template>
  <template v-else>
    <button class="button primary" :disabled="busy" @click="start()">新建手册</button>
    <p v-if="!books.length && !busy">暂无已发布的手册</p>
    <button v-for="b in books" :key="b.id" class="book" :disabled="busy" @click="view(b.id)">
      <b>{{b.name}} · v{{b.version}}</b> <small>{{b.content_hash.slice(0,12)}} · 查看全文</small>
    </button>
  </template>
  <button v-if="editing || active || error" class="button secondary" :disabled="busy" @click="list">返回列表</button>
  <p v-if="busy" role="status">正在处理…</p>
  <div v-if="error" class="error-box" role="alert">{{error}}</div>
</template>
<style scoped>
.book{display:flex;justify-content:space-between;width:100%;text-align:left;padding:14px 0;gap:12px;border-bottom:1px solid #dee5f1;color:#26498f;overflow-wrap:anywhere}
small{flex-shrink:0}
p,pre{white-space:pre-wrap;line-height:1.8;font-size:13px;color:#526580;margin:12px 0}
pre{max-height:38vh;overflow:auto;background:#f4f7fd;padding:14px;border-radius:10px}
.button{margin-right:8px}
</style>
