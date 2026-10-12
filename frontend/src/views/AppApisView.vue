<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import * as api from '../api/client'
import { summaryIsPublished, summaryResponseFormatLabel } from '../open/call'
import type { App, EndpointSummary, TestStatus } from '../types'

const route = useRoute()
const router = useRouter()
const app = ref<App | null>(null)
const rows = ref<EndpointSummary[]>([])
const error = ref('')

function statusText(status: TestStatus): string {
  if (status === 'passed') return '整份脚本已通过'
  if (status === 'failed') return '测过，未通过'
  if (status === 'unknown') return '结果未知'
  return '还没测过'
}

function publishLabel(row: EndpointSummary): string {
  return summaryIsPublished(row) ? '已发布' : '未发布'
}

function formatLabel(row: EndpointSummary): string {
  return summaryResponseFormatLabel(row)
}

async function reload() {
  error.value = ''
  const appId = String(route.params.appId || '')
  try {
    app.value = await api.getApp(appId)
    const list = await api.listEndpoints(appId)
    // 容忍缺字段：不因缺 published / responseShape 报错
    rows.value = Array.isArray(list) ? list : []
  } catch (err) {
    app.value = null
    error.value = err instanceof Error ? err.message : '加载失败'
  }
}

onMounted(reload)
watch(() => route.params.appId, reload)

function openRow(row: EndpointSummary) {
  router.push(`/apps/${row.appId}/endpoints/${row.id}`)
}
</script>

<template>
  <p v-if="error" class="badbox">{{ error }}</p>
  <template v-else-if="app">
    <div class="crumb">
      <button @click="router.push('/')">应用管理</button>
      / {{ app.name }}
    </div>
    <div class="top">
      <div>
        <h1>{{ app.name }}</h1>
        <p class="sub">标识 {{ app.code }}。接口都挂在这个应用下面，每个接口只用一个数据源。</p>
      </div>
      <div style="display:flex;gap:12px"><button class="btn line" @click="router.push(`/apps/${app.id}/sql-assets`)">SQL 库</button><button class="btn" @click="router.push(`/apps/${app.id}/endpoints/new`)">新建接口</button></div>
    </div>
    <table v-if="rows.length" class="data">
      <thead>
        <tr>
          <th>接口名称</th>
          <th>路径</th>
          <th>方式</th>
          <th>数据源</th>
          <th>状态</th>
          <th>返回格式</th>
          <th>测试</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in rows" :key="row.id" class="click" @click="openRow(row)">
          <td>{{ row.name || '未命名' }}</td>
          <td>{{ row.path || '—' }}</td>
          <td>{{ row.method }}</td>
          <td>{{ row.datasourceName }}</td>
          <td>
            <span class="dot" :class="summaryIsPublished(row) ? '' : 'muted'"></span>
            <span :class="summaryIsPublished(row) ? 'tag-pub' : 'tag-unpub'">{{ publishLabel(row) }}</span>
          </td>
          <td>{{ formatLabel(row) }}</td>
          <td>
            <span v-if="row.testStatus === 'passed'" class="dot"></span>
            <span v-else class="dot" :class="row.testStatus === 'unknown' ? 'warn' : 'muted'"></span>
            {{ statusText(row.testStatus) }}
          </td>
        </tr>
      </tbody>
    </table>
    <div v-else class="empty">这个应用下还没有接口。新建时名称、路径、JSON、SQL 和参数都是空的。</div>
  </template>
</template>
