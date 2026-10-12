<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import * as api from '../api/client'
import type { App } from '../types'

const router = useRouter()
const apps = ref<App[]>([])
const open = ref(false)
const name = ref('')
const code = ref('')
const error = ref('')

async function reload() {
  apps.value = await api.listApps()
}

onMounted(reload)

function reset() {
  name.value = ''
  code.value = ''
  error.value = ''
  open.value = true
}

async function create() {
  error.value = ''
  try {
    const app = await api.createApp({ name: name.value, code: code.value })
    open.value = false
    await router.push(`/apps/${app.id}`)
  } catch (err) {
    error.value = err instanceof Error ? err.message : '创建失败'
  }
}

async function remove(app: App) {
  const ok = window.confirm(app.endpointCount
    ? `删除应用「${app.name}」会一并去掉下面的 ${app.endpointCount} 个接口。确定删除？`
    : `确定删除应用「${app.name}」？`)
  if (!ok) return
  await api.deleteApp(app.id)
  await reload()
}
</script>

<template>
  <div class="top">
    <div>
      <h1>应用管理</h1>
      <p class="sub">先建应用，再在应用下面建接口。</p>
    </div>
    <button class="btn" @click="reset">新建应用</button>
  </div>
  <table v-if="apps.length" class="data">
    <thead>
      <tr><th>应用名称</th><th>标识</th><th>接口数</th><th>操作</th></tr>
    </thead>
    <tbody>
      <tr v-for="app in apps" :key="app.id" class="click" @click="router.push(`/apps/${app.id}`)">
        <td>{{ app.name }}</td>
        <td>{{ app.code }}</td>
        <td>{{ app.endpointCount }}</td>
        <td>
          <button class="linkish" @click.stop="router.push(`/apps/${app.id}`)">进入</button>
          <button class="linkish" style="margin-left: 12px; color: var(--danger)" @click.stop="remove(app)">删除</button>
        </td>
      </tr>
    </tbody>
  </table>
  <div v-else class="empty">还没有应用。先新建一个，再进去配接口。</div>

  <div v-if="open" class="mask" @click.self="open = false">
    <div class="modal" style="width: min(480px, 100%)">
      <h2>新建应用</h2>
      <p class="sub">应用建好后，再到里面新增接口。这里不预置接口。</p>
      <div class="field" style="margin-top: 12px">
        <label class="lbl">应用名称</label>
        <input v-model="name" placeholder="例如 订单中心" />
      </div>
      <div class="field">
        <label class="lbl">标识</label>
        <input v-model="code" placeholder="例如 orders" />
      </div>
      <p v-if="error" class="inline-error">{{ error }}</p>
      <div class="foot">
        <button class="btn ghost" @click="open = false">取消</button>
        <button class="btn" @click="create">创建并进入</button>
      </div>
    </div>
  </div>
</template>
