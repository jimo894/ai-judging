<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { api, type RecordData } from '../api'
const users = ref<RecordData[]>([]), username = ref(''), password = ref(''), confirmation = ref('')
const error = ref(''), message = ref(''), busy = ref(false)
async function load() { users.value = await api('/users') }
onMounted(async () => { try { await load() } catch (e) { error.value = (e as Error).message } })
async function create() {
  if (busy.value) return
  error.value = ''; message.value = ''
  if (password.value !== confirmation.value) { error.value = '两次输入的密码不一致'; return }
  busy.value = true
  try {
    const user = await api('/users', 'POST', { username: username.value, password: password.value })
    username.value = ''; password.value = ''; confirmation.value = ''
    await load(); message.value = `账号 ${user.username} 已创建，可在项目与权限中添加为成员。`
  } catch (e) { error.value = (e as Error).message }
  finally { busy.value = false }
}
</script>
<template>
  <section class="panel account-panel">
    <div class="panel-heading"><div><h2>平台账号管理</h2><p>新建账号默认没有项目权限，加入项目后获得相应角色。</p></div></div>
    <form class="account-form" @submit.prevent="create">
      <div class="form-row"><label>新账号<input v-model="username" autocomplete="off" minlength="3" maxlength="32" pattern="[a-zA-Z0-9_-]{3,32}" required/></label><label>初始密码<input v-model="password" type="password" autocomplete="new-password" minlength="8" maxlength="64" required/></label><label>确认初始密码<input v-model="confirmation" type="password" autocomplete="new-password" minlength="8" maxlength="64" required/></label></div>
      <div v-if="error" class="error-box" role="alert">{{error}}</div><p v-if="message" role="status">{{message}}</p><button class="button primary" :disabled="busy">创建账号</button>
    </form>
    <div class="table-wrap"><table><thead><tr><th>账号</th><th>平台权限</th><th>状态</th></tr></thead><tbody><tr v-for="user in users" :key="user.username"><td>{{user.username}}</td><td>{{user.system_role==='ADMIN'?'平台管理员':'普通账号'}}</td><td>{{user.status==='ACTIVE'?'正常':'停用'}}</td></tr></tbody></table></div>
  </section>
</template>
