<script setup lang="ts">
import { ref } from 'vue'
import { ArrowRight, ShieldCheck } from 'lucide-vue-next'
import { api, type RecordData } from '../api'

defineProps<{ message: string }>()
const emit = defineEmits<{ authenticated: [user: RecordData] }>()
const mode = ref('login'), username = ref('admin'), password = ref('Demo2026!'), confirmation = ref('')
const error = ref(''), loading = ref(false), demoAccount = ref('admin')
function changeMode(next: string) {
  mode.value = next; error.value = ''; username.value = ''; password.value = ''; confirmation.value = ''
}
function chooseDemo() { username.value = demoAccount.value; password.value = 'Demo2026!' }
async function submit() {
  if (loading.value) return
  error.value = ''
  if (mode.value === 'register' && password.value !== confirmation.value) { error.value = '两次输入的密码不一致'; return }
  loading.value = true
  try {
    const user = await api('/auth/' + mode.value, 'POST', { username: username.value, password: password.value })
    password.value = ''; confirmation.value = ''; emit('authenticated', user)
  } catch (e) { error.value = (e as Error).message }
  finally { loading.value = false }
}
</script>

<template>
  <form class="login-card" @submit.prevent="submit">
    <span class="pill info">团队评测工作空间</span>
    <h2>{{mode === 'login' ? '欢迎进入 AgentLens' : '创建你的账号'}}</h2>
    <p>{{mode === 'login' ? '登录后继续你的项目和评测。' : '注册后可创建项目，或请管理员将你加入团队。'}}</p>
    <div class="tabs auth-tabs">
      <button type="button" :class="{active:mode==='login'}" @click="changeMode('login')">登录</button>
      <button type="button" :class="{active:mode==='register'}" @click="changeMode('register')">注册</button>
    </div>
    <label>账号<input v-model="username" autocomplete="username" minlength="3" maxlength="32" pattern="[a-zA-Z0-9_-]{3,32}" placeholder="3–32 位字母、数字、_ 或 -" required/></label>
    <label>密码<input v-model="password" type="password" :autocomplete="mode==='login'?'current-password':'new-password'" minlength="8" maxlength="64" placeholder="8–64 个字符" required/></label>
    <label v-if="mode==='register'">确认密码<input v-model="confirmation" type="password" autocomplete="new-password" minlength="8" maxlength="64" required/></label>
    <div v-if="error || message" class="error-box" role="alert">{{error || message}}</div>
    <button class="button primary full" :disabled="loading">{{loading?'正在处理…':mode==='login'?'进入工作空间':'注册并进入'}}<ArrowRight :size="17"/></button>
    <div class="login-note"><ShieldCheck :size="17"/><span>刷新页面可保持登录。公共电脑使用后请退出。</span></div>
    <details v-if="mode==='login'" class="demo-login"><summary>使用演示账号</summary><label>演示身份<select v-model="demoAccount" @change="chooseDemo"><option value="admin">admin · 平台管理员</option><option value="developer">developer · 开发者</option><option value="reviewer">reviewer · 评审者</option><option value="outsider">outsider · 隔离验证账号</option></select></label><button type="button" class="text-button" @click="chooseDemo">填入演示账号</button><p>初始演示密码：Demo2026!；修改后请使用新密码。</p></details>
  </form>
</template>
