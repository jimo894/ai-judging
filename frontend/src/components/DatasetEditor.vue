<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, ApiError, type RecordData as R } from '../api'

const props = defineProps<{ dataset: R; readonly: boolean }>()
const emit = defineEmits<{ saved: [dataset: R] }>()
const tagOptions = ['常规问答', '工具调用', '边界拒答', '多轮追问', '安全合规']
type Row = { data: R; evidence: string; args: string; contains: string; not_contains: string; argsError: string }
const rows = ref<Row[]>(props.dataset.cases.map((original: R) => {
  const data = JSON.parse(JSON.stringify(original))
  return { data, evidence: (data.evidence || []).join('\n'), args: data.checks?.tool_args === undefined ? '' : JSON.stringify(data.checks.tool_args, null, 2), contains: '', not_contains: '', argsError: '' }
}))
const selected = ref(0), busy = ref(false), error = ref(''), locked = ref(false)
const readOnly = computed(() => props.readonly || props.dataset.status !== 'DRAFT' || locked.value)
const current = computed(() => rows.value[selected.value])
function checks(row: Row): R { return row.data.checks ||= {} }
function addCase() {
  if (readOnly.value || rows.value.length >= 1000) return
  let number = rows.value.length + 1
  while (rows.value.some(row => row.data.case_id === `CASE-${String(number).padStart(3, '0')}`)) number++
  rows.value.push({ data: { case_id: `CASE-${String(number).padStart(3, '0')}`, input: '', reference: '', tags: [], checks: {} }, evidence: '', args: '', contains: '', not_contains: '', argsError: '' })
  selected.value = rows.value.length - 1
}
function removeCase(index: number) {
  if (readOnly.value) return
  rows.value.splice(index, 1)
  if (selected.value > index) selected.value--
  selected.value = Math.max(0, Math.min(selected.value, rows.value.length - 1))
}
function addToken(row: Row, key: 'contains' | 'not_contains') {
  if (readOnly.value) return
  const value = row[key].trim()
  if (!value) return
  const list: string[] = checks(row)[key] ||= []
  if (!list.includes(value)) list.push(value)
  row[key] = ''
}
function removeToken(row: Row, key: string, index: number) {
  if (readOnly.value) return
  checks(row)[key].splice(index, 1)
  if (!checks(row)[key].length) delete checks(row)[key]
}
function toggleTag(row: Row, tag: string, enabled: boolean) {
  const tags: string[] = row.data.tags ||= []
  row.data.tags = enabled ? [...new Set([...tags, tag])] : tags.filter(value => value !== tag)
}
function setEquals(row: Row, enabled: boolean) {
  if (enabled) checks(row).equals = ''
  else delete checks(row).equals
}
function validateArgs(row: Row): boolean {
  row.argsError = ''
  if (!row.args.trim()) return true
  try {
    const parsed = JSON.parse(row.args)
    if (parsed === null || Array.isArray(parsed) || typeof parsed !== 'object') row.argsError = '工具参数必须是 JSON 对象，例如 {"order_id":"123"}。'
    else if (!row.data.checks?.tool?.trim()) row.argsError = '填写工具参数时，请同时填写工具名称。'
  } catch { row.argsError = 'JSON 格式不正确，请检查双引号、逗号和括号。' }
  return !row.argsError
}
async function save() {
  if (readOnly.value || busy.value) return
  error.value = ''
  if (!rows.value.length) { error.value = '至少保留一条用例后再保存。'; return }
  let invalid = -1
  rows.value.forEach((row, index) => {
    addToken(row, 'contains'); addToken(row, 'not_contains')
    if (!validateArgs(row) && invalid === -1) invalid = index
  })
  if (invalid !== -1) { selected.value = invalid; return }
  const cases = rows.value.map(row => {
    const data: R = JSON.parse(JSON.stringify(row.data))
    if (row.evidence.trim() || data.evidence !== undefined) data.evidence = row.evidence.split(/\r?\n/).map(line => line.trim()).filter(Boolean)
    if (data.checks) {
      if (typeof data.checks.tool === 'string' && !data.checks.tool.trim()) delete data.checks.tool
      if (row.args.trim()) data.checks.tool_args = JSON.parse(row.args)
      else delete data.checks.tool_args
    }
    return data
  })
  busy.value = true
  try { emit('saved', await api(`/datasets/${props.dataset.id}/cases`, 'PUT', { cases })) }
  catch (e) { error.value = (e as Error).message; if (e instanceof ApiError && e.status === 409) locked.value = true }
  finally { busy.value = false }
}
async function fork() {
  if (busy.value) return
  busy.value = true; error.value = ''
  try { emit('saved', await api(`/datasets/${props.dataset.id}/fork`, 'POST')) }
  catch (e) { error.value = (e as Error).message }
  finally { busy.value = false }
}
</script>

<template>
  <div class="dataset-editor">
    <h2>{{readOnly ? '查看已发布版本' : '编辑数据集'}} · {{dataset.name}}</h2>
    <p>{{readOnly ? '已发布内容不可修改，可复制为新草稿继续维护。' : '用例及规则一起保存；关闭弹窗前请保存修改。'}}</p>
    <div v-if="error" class="error-box" role="alert">{{error}}</div>
    <div class="editor-grid">
      <section class="panel case-list" aria-label="用例列表">
        <div class="panel-heading"><strong>{{rows.length}} 条用例</strong><button v-if="!readOnly" type="button" class="button secondary" :disabled="busy || rows.length>=1000" @click="addCase">新增用例</button></div>
        <div v-for="(row,index) in rows" :key="index" class="case-row">
          <button type="button" class="case-select" :class="{selected:index===selected}" :aria-pressed="index===selected" @click="selected=index"><strong>{{row.data.case_id || '未填写编号'}}</strong><small>{{row.data.input || '待填写问题'}}</small><span v-if="row.argsError" class="pill warning">参数待修正</span></button>
          <button v-if="!readOnly" type="button" class="text-button" :aria-label="`删除用例 ${row.data.case_id}`" :disabled="busy" @click="removeCase(index)">删除</button>
        </div>
      </section>
      <form v-if="current" @submit.prevent="save" novalidate>
        <fieldset :disabled="readOnly || busy">
          <label>用例编号（case_id）<input v-model="current.data.case_id" maxlength="80" required/></label>
          <label>问题（input）<textarea v-model="current.data.input" rows="3" required/></label>
          <label>参考答案（reference）<textarea v-model="current.data.reference" rows="3"/></label>
          <div class="tag-options"><strong>场景标签</strong><label v-for="tag in tagOptions" :key="tag" class="checkbox"><input type="checkbox" :checked="current.data.tags?.includes(tag)" @change="toggleTag(current,tag,($event.target as HTMLInputElement).checked)"/>{{tag}}</label></div>
          <div v-if="current.data.tags?.some((tag:string)=>!tagOptions.includes(tag))" class="legacy-tags"><small>保留原有标签：</small><span v-for="tag in current.data.tags.filter((tag:string)=>!tagOptions.includes(tag))" :key="tag" class="pill neutral">{{tag}}<button type="button" :disabled="readOnly || busy" :aria-label="`移除标签 ${tag}`" @click="toggleTag(current,tag,false)">×</button></span></div>
          <label>证据（evidence，一行一条）<textarea v-model="current.evidence" rows="3"/></label>
          <h3>检查规则</h3>
          <div v-for="key in (['contains','not_contains'] as const)" :key="key" class="token-field">
            <label :for="`tokens-${key}`">{{key==='contains'?'必须包含（contains）':'禁止包含（not_contains）'}}</label>
            <div class="token-list"><span v-for="(token,index) in current.data.checks?.[key] || []" :key="index" class="pill neutral">{{token}}<button type="button" :aria-label="`移除 ${token}`" @click="removeToken(current,key,index)">×</button></span></div>
            <div class="form-row"><input :id="`tokens-${key}`" v-model="current[key]" placeholder="输入一项，回车添加" @keydown.enter.prevent="addToken(current,key)"/><button type="button" class="button secondary" :aria-label="`添加 ${key}`" @click="addToken(current,key)">添加</button></div>
          </div>
          <label class="checkbox"><input type="checkbox" :checked="current.data.checks?.equals !== undefined" @change="setEquals(current,($event.target as HTMLInputElement).checked)"/>启用精确匹配</label>
          <label v-if="current.data.checks?.equals !== undefined">精确值（equals）<input v-model="current.data.checks.equals" placeholder="允许匹配空字符串"/></label>
          <label class="checkbox"><input type="checkbox" :checked="current.data.checks?.manual === true" @change="checks(current).manual=($event.target as HTMLInputElement).checked"/>人工审核（manual）</label>
          <label>工具名称（tool）<input :value="current.data.checks?.tool || ''" @input="checks(current).tool=($event.target as HTMLInputElement).value;validateArgs(current)"/></label>
          <label>工具参数（tool_args，JSON 对象）<textarea v-model="current.args" rows="4" :aria-invalid="!!current.argsError" :aria-describedby="current.argsError?'tool-args-error':undefined" placeholder='{"order_id":"123"}' @input="validateArgs(current)"/></label>
          <p v-if="current.argsError" id="tool-args-error" class="warning-text" role="alert">{{current.argsError}}</p>
        </fieldset>
        <button v-if="!readOnly" class="button primary full" :disabled="busy || rows.some(row=>!!row.argsError)">{{busy?'正在保存…':'保存全部用例'}}</button>
      </form>
      <div v-else class="panel empty-state">暂无用例，请新增至少一条用例。</div>
    </div>
    <button v-if="readOnly" type="button" class="button primary" :disabled="busy" @click="fork">复制为新草稿</button>
  </div>
</template>

<style scoped>
.editor-grid{display:grid;grid-template-columns:160px minmax(0,1fr);gap:20px;margin:20px 0}.case-list{align-self:start;max-height:65vh;overflow:auto}.panel-heading{padding:12px;gap:10px;flex-wrap:wrap}.case-row{padding:8px;border-top:1px solid #edf0f6}.case-select{display:block;width:100%;text-align:left;border:0;background:transparent;padding:8px;cursor:pointer;border-radius:6px;overflow-wrap:anywhere}.case-select.selected{background:#eef1ff}.case-select small{display:block;margin-top:6px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.case-row>.text-button{padding:4px 8px}fieldset{border:0;margin:0;padding:0;min-width:0}fieldset:disabled{opacity:.7}.tag-options{display:flex;flex-wrap:wrap;gap:8px 12px}.tag-options>strong{width:100%}.tag-options .checkbox{margin:0}.token-field{margin:18px 0}.token-field>label{margin-bottom:8px}.token-list,.legacy-tags{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:8px}.pill button{border:0;background:transparent;cursor:pointer;color:inherit;margin-left:5px}.form-row input{min-width:0;flex:1}.form-row .button{flex-shrink:0}.dataset-editor>p{line-height:1.7;color:#7c8ea9}.error-box{white-space:pre-line}.warning-text{margin-top:4px}@media(max-width:600px){.editor-grid{grid-template-columns:1fr}.case-list{max-height:180px}}
</style>
