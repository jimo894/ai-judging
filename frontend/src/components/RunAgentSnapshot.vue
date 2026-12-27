<script setup lang="ts">
import { ref } from 'vue'
import { api, type RecordData } from '../api'
import AgentDiff from './AgentDiff.vue'

const props = defineProps<{id:string}>()
const snapshot = ref<RecordData>(), loading = ref(false), error = ref('')
async function load() {
  if (snapshot.value) { snapshot.value = undefined; return }
  loading.value = true
  error.value = ''
  try { snapshot.value = await api('/agents/'+encodeURIComponent(props.id)) }
  catch(e) { error.value = (e as Error).message }
  finally { loading.value = false }
}
</script>
<template>
  <div class="snapshot">
    <button class="text-button" :disabled="loading" @click="load">{{loading?'正在加载…':snapshot?'收起快照':'查看本批次 Agent 完整快照'}}</button>
    <p v-if="error" role="alert">{{error}}</p>
    <template v-if="snapshot">
      <p>{{snapshot.name}} · v{{snapshot.version}} · {{snapshot.id}} · {{snapshot.change_note}}</p>
      <AgentDiff :left="snapshot" :right="snapshot"/>
    </template>
  </div>
</template>
<style scoped>
.snapshot {overflow-wrap:anywhere;margin:16px 0}
.snapshot p {margin:10px 0;font-size:13px}
</style>
