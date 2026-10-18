<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, onServerPrefetch, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  Plus, Database, ArrowLeft, CheckCircle2, XCircle, Clock,
  AlertCircle, AlertTriangle, Search, Layers, FileCode2, ArrowRight, Trash2, X,
  RefreshCw, Loader2
} from 'lucide-vue-next'
import * as api from '../api/client'
import { summaryIsPublished, summaryResponseFormatLabel } from '../open/call'
import type { App, EndpointSummary, TestStatus } from '../types'
import UiSelect from '../components/UiSelect.vue'

const methodOptions = [
  { label: '所有请求方式', value: 'all' },
  { label: 'GET', value: 'GET', badge: 'GET', desc: '查询/读取' },
  { label: 'POST', value: 'POST', badge: 'POST', desc: '提交/变更' },
  { label: 'PUT', value: 'PUT', badge: 'PUT' },
  { label: 'DELETE', value: 'DELETE', badge: 'DELETE' },
]

const props = defineProps<{
  initialApp?: App | null
  initialRows?: EndpointSummary[]
  initialAppToDelete?: App | null
  initialDeletingApp?: boolean
  initialDeleteAppError?: string
  initialEndpointToDelete?: EndpointSummary | null
  initialDeletingEndpoint?: boolean
  initialDeleteEndpointError?: string
  initialRefreshError?: string
  initialLoading?: boolean
}>()

const route = useRoute()
const router = useRouter()
const app = ref<App | null>(props.initialApp || null)
const rows = ref<EndpointSummary[]>(props.initialRows || [])
const loading = ref(props.initialLoading !== undefined ? props.initialLoading : true)
const error = ref('')
const refreshError = ref(props.initialRefreshError || '')
const search = ref('')
const filterStatus = ref<'all' | 'published' | 'draft'>('all')
const filterMethod = ref<string>('all')

// Deletion modal states
const appToDelete = ref<App | null>(props.initialAppToDelete || null)
const deletingApp = ref(props.initialDeletingApp || false)
const deleteAppError = ref(props.initialDeleteAppError || '')

const endpointToDelete = ref<EndpointSummary | null>(props.initialEndpointToDelete || null)
const deletingEndpoint = ref(props.initialDeletingEndpoint || false)
const deleteEndpointError = ref(props.initialDeleteEndpointError || '')

// Shared route cache management states
const refreshAllCacheBusy = ref(false)
const allCacheSuccess = ref<string | null>(null)
const allCacheError = ref<string | null>(null)
const allCacheWritten = ref<number | null>(null)
const allCacheFailed = ref<number | null>(null)

// Generation/lifecycle guards
let activeSeq = 0
let deletionGeneration = 0
const isUnmounted = ref(false)

async function refreshAllCache() {
  if (refreshAllCacheBusy.value || deletingApp.value || isUnmounted.value) return
  refreshAllCacheBusy.value = true
  allCacheError.value = null
  allCacheSuccess.value = null
  allCacheWritten.value = null
  allCacheFailed.value = null
  try {
    const res = await api.refreshAllPublishedRouteCache()
    allCacheWritten.value = res.written
    allCacheFailed.value = res.failed
    if (res.cacheReady) {
      allCacheSuccess.value = res.message || `全量接口缓存已刷新：成功写入 ${res.written} 个，失败 ${res.failed} 个`
    } else {
      allCacheError.value = res.message || `全量缓存刷新未就绪：成功写入 ${res.written} 个，失败 ${res.failed} 个，请检查 Redis 后重试`
    }
  } catch (err) {
    if (err instanceof api.ApiError && err.status === 503) {
      allCacheError.value = err.message || '已发布接口缓存未启用或服务不可用'
    } else {
      allCacheError.value = err instanceof Error ? err.message : '全量缓存刷新失败'
    }
  } finally {
    refreshAllCacheBusy.value = false
  }
}

function currentDeletion(generation: number, appId: string): boolean {
  return (
    !isUnmounted.value &&
    generation === deletionGeneration &&
    String(route.params.appId || '') === appId
  )
}

function statusText(status: TestStatus): string {
  if (status === 'passed') return '测试通过'
  if (status === 'failed') return '测试未通过'
  if (status === 'unknown') return '状态未知'
  return '尚未测试'
}

function publishLabel(row: EndpointSummary): string {
  return summaryIsPublished(row) ? '线上运行' : '未发布草稿'
}

function formatLabel(row: EndpointSummary): string {
  return summaryResponseFormatLabel(row)
}

async function reload() {
  activeSeq++
  const seq = activeSeq
  const targetAppId = String(route.params.appId || '')
  if (!targetAppId) return

  error.value = ''
  loading.value = true

  try {
    const appData = await api.getApp(targetAppId)
    const list = await api.listEndpoints(targetAppId)
    if (isUnmounted.value || seq !== activeSeq || String(route.params.appId || '') !== targetAppId) {
      return
    }
    app.value = appData
    rows.value = Array.isArray(list) ? list : []
  } catch (err) {
    if (isUnmounted.value || seq !== activeSeq || String(route.params.appId || '') !== targetAppId) {
      return
    }
    app.value = null
    error.value = err instanceof Error ? err.message : '加载失败'
  } finally {
    if (!isUnmounted.value && seq === activeSeq && String(route.params.appId || '') === targetAppId) {
      loading.value = false
    }
  }
}

onMounted(() => {
  reload()
})

onServerPrefetch(reload)

onBeforeUnmount(() => {
  isUnmounted.value = true
  activeSeq++
})

watch(() => route.params.appId, (newId, oldId) => {
  if (newId !== oldId) {
    deletionGeneration++
    appToDelete.value = null
    endpointToDelete.value = null
    deleteAppError.value = ''
    deleteEndpointError.value = ''
    deletingApp.value = false
    deletingEndpoint.value = false
    refreshAllCacheBusy.value = false
    allCacheSuccess.value = null
    allCacheError.value = null
    allCacheWritten.value = null
    allCacheFailed.value = null
    reload()
  }
})

const publishedCount = computed(() => rows.value.filter(r => summaryIsPublished(r)).length)
const draftCount = computed(() => rows.value.filter(r => !summaryIsPublished(r)).length)

const filteredRows = computed(() => {
  let list = rows.value
  const q = search.value.trim().toLowerCase()
  if (q) {
    list = list.filter(r =>
      (r.name && r.name.toLowerCase().includes(q)) ||
      (r.path && r.path.toLowerCase().includes(q))
    )
  }
  if (filterStatus.value === 'published') {
    list = list.filter(r => summaryIsPublished(r))
  } else if (filterStatus.value === 'draft') {
    list = list.filter(r => !summaryIsPublished(r))
  }
  if (filterMethod.value !== 'all') {
    list = list.filter(r => r.method.toUpperCase() === filterMethod.value)
  }
  return list
})

function openRow(row: EndpointSummary) {
  router.push(`/apps/${row.appId}/endpoints/${row.id}`)
}

// Application Deletion Handlers
function promptDeleteApp() {
  if (deletingApp.value || deletingEndpoint.value) return
  if ((app.value?.endpointCount || 0) > 0) return
  deleteAppError.value = ''
  appToDelete.value = app.value ? { ...app.value } : null
}

function cancelDeleteApp() {
  if (deletingApp.value) return
  appToDelete.value = null
  deleteAppError.value = ''
}

async function confirmDeleteApp() {
  const target = appToDelete.value
  if (!target || deletingApp.value) return
  if ((target.endpointCount || 0) > 0) {
    deleteAppError.value = '请先删除该应用下的所有接口后再删除应用'
    return
  }
  deletionGeneration++
  const gen = deletionGeneration
  deletingApp.value = true
  deleteAppError.value = ''
  const currentAppId = target.id

  try {
    await api.deleteApp(currentAppId)
  } catch (err) {
    if (!currentDeletion(gen, currentAppId)) {
      return
    }
    deleteAppError.value = err instanceof Error ? err.message : '删除应用失败'
    deletingApp.value = false
    return
  }

  if (!currentDeletion(gen, currentAppId)) {
    return
  }
  appToDelete.value = null
  deletingApp.value = false

  await router.push('/')
}

const appDeletePromptText = computed(() => {
  if (!appToDelete.value) return ''
  return `确定删除应用「${appToDelete.value.name}」（${appToDelete.value.code}）？此操作不可撤销。仅允许删除当前没有接口的应用；删除后将移除该应用的 SQL 资产与历史版本修订；业务数据库数据、共享数据源与历史调用日志将保留。`
})

// Endpoint Deletion Handlers
function promptDeleteEndpoint(row: EndpointSummary) {
  if (deletingEndpoint.value || deletingApp.value) return
  deleteEndpointError.value = ''
  endpointToDelete.value = { ...row }
}

function cancelDeleteEndpoint() {
  if (deletingEndpoint.value) return
  endpointToDelete.value = null
  deleteEndpointError.value = ''
}

async function confirmDeleteEndpoint() {
  const target = endpointToDelete.value
  if (!target || deletingEndpoint.value) return
  deletionGeneration++
  const gen = deletionGeneration
  deletingEndpoint.value = true
  deleteEndpointError.value = ''
  const targetAppId = target.appId
  const targetEndpointId = target.id

  try {
    await api.deleteEndpoint(targetAppId, targetEndpointId)
  } catch (err) {
    if (!currentDeletion(gen, targetAppId)) {
      return
    }
    deleteEndpointError.value = err instanceof Error ? err.message : '删除接口失败'
    deletingEndpoint.value = false
    return
  }

  if (!currentDeletion(gen, targetAppId)) {
    return
  }

  // 成功删除后关闭弹窗并清除状态
  endpointToDelete.value = null
  deletingEndpoint.value = false

  // 先行从本地视图中剔除已删除接口以提供即时反馈，同时更新计数
  rows.value = rows.value.filter(r => r.id !== targetEndpointId)
  if (app.value) {
    app.value = {
      ...app.value,
      endpointCount: Math.max(0, (app.value.endpointCount || 0) - 1),
    }
  }
  refreshError.value = ''

  // 刷新本应用统计与列表
  try {
    const [freshApp, freshList] = await Promise.all([
      api.getApp(targetAppId),
      api.listEndpoints(targetAppId),
    ])
    if (!currentDeletion(gen, targetAppId)) {
      return
    }
    app.value = freshApp
    rows.value = Array.isArray(freshList) ? freshList : []
  } catch (err) {
    if (!currentDeletion(gen, targetAppId)) {
      return
    }
    const refreshMsg = err instanceof Error ? err.message : '网络异常'
    refreshError.value = `接口「${target.name || target.path}」已成功删除，但刷新接口列表失败（${refreshMsg}）。`
  }
}

async function retryRefresh() {
  refreshError.value = ''
  const targetAppId = String(route.params.appId || '')
  if (!targetAppId) return
  try {
    const [freshApp, freshList] = await Promise.all([
      api.getApp(targetAppId),
      api.listEndpoints(targetAppId),
    ])
    if (isUnmounted.value || String(route.params.appId || '') !== targetAppId) {
      return
    }
    app.value = freshApp
    rows.value = Array.isArray(freshList) ? freshList : []
  } catch (err) {
    if (isUnmounted.value || String(route.params.appId || '') !== targetAppId) {
      return
    }
    const refreshMsg = err instanceof Error ? err.message : '网络异常'
    refreshError.value = `刷新接口列表仍失败（${refreshMsg}）。`
  }
}

const endpointDeletePromptText = computed(() => {
  if (!endpointToDelete.value) return ''
  const isPub = summaryIsPublished(endpointToDelete.value)
  const name = endpointToDelete.value.name || '未命名接口'
  const methodPath = `${endpointToDelete.value.method} ${endpointToDelete.value.path || '—'}`
  if (isPub) {
    return `确定删除接口「${name}」（${methodPath}）？该接口当前处于线上运行状态，删除后将立即下线并停止后续新请求调用（已捕获执行快照的在途请求可继续完成）；历史版本配置将被移除，不可撤销；历史调用日志将保留。`
  }
  return `确定删除接口「${name}」（${methodPath}）？此操作不可撤销，接口草稿与历史版本配置将被移除；历史调用日志将保留。`
})

defineExpose({
  app,
  rows,
  loading,
  error,
  refreshError,
  search,
  filterStatus,
  filterMethod,
  publishedCount,
  draftCount,
  filteredRows,
  appToDelete,
  deletingApp,
  deleteAppError,
  appDeletePromptText,
  promptDeleteApp,
  cancelDeleteApp,
  confirmDeleteApp,
  endpointToDelete,
  deletingEndpoint,
  deleteEndpointError,
  endpointDeletePromptText,
  promptDeleteEndpoint,
  cancelDeleteEndpoint,
  confirmDeleteEndpoint,
  retryRefresh,
  reload,
  refreshAllCache,
  refreshAllCacheBusy,
  allCacheSuccess,
  allCacheError,
  allCacheWritten,
  allCacheFailed,
})
</script>

<template>
  <div class="app-apis-page">
    <p v-if="error" class="badbox">{{ error }}</p>

    <template v-else-if="app">
      <!-- Breadcrumb Bar -->
      <nav class="app-crumb-bar">
        <button class="crumb-back-btn" @click="router.push('/')">
          <ArrowLeft :size="13" /> 应用列表
        </button>
        <span class="crumb-sep">/</span>
        <span class="crumb-current">{{ app.name }}</span>
        <code class="crumb-code-pill">{{ app.code }}</code>
      </nav>

      <!-- App Header Banner -->
      <header class="app-hero-card">
        <div class="hero-main-info">
          <div class="hero-avatar-box">
            <Layers :size="22" />
          </div>
          <div>
            <div class="hero-title-row">
              <h1>{{ app.name }}</h1>
              <span class="app-code-badge">{{ app.code }}</span>
            </div>
            <p class="hero-desc">业务接口挂载于此应用命名空间下，每个接口独立配置数据源、SQL 业务脚本与入参/出参外壳规范。</p>
          </div>
        </div>

        <div class="hero-action-buttons">
          <button class="btn btn-primary" @click="router.push(`/apps/${app.id}/endpoints/new`)">
            <Plus :size="15" /> 新建接口
          </button>
          <button
            type="button"
            class="btn line btn-refresh-all-cache"
            :disabled="refreshAllCacheBusy || deletingApp"
            @click="refreshAllCache"
            title="一键重建并刷新全部已发布接口缓存"
          >
            <Loader2 v-if="refreshAllCacheBusy" :size="14" class="spin" />
            <RefreshCw v-else :size="14" />
            <span>{{ refreshAllCacheBusy ? '刷新中…' : '刷新全部缓存' }}</span>
          </button>
          <button
            class="btn danger btn-del-app"
            :title="app.endpointCount > 0 ? '请先删除该应用下的所有接口' : '删除应用'"
            aria-label="删除应用"
            :disabled="deletingApp || app.endpointCount > 0"
            @click="promptDeleteApp"
          >
            <Trash2 :size="14" />
            <span>删除应用</span>
          </button>
          <span v-if="app.endpointCount > 0" class="delete-blocked-hint">请先删除该应用下的所有接口</span>
        </div>
      </header>

      <!-- Cache Refresh Success Banner -->
      <div v-if="allCacheSuccess" class="cache-status-banner success" role="status">
        <div class="alert-content">
          <CheckCircle2 :size="16" class="alert-ico" />
          <span>{{ allCacheSuccess }}</span>
          <span v-if="allCacheWritten !== null" class="cache-count-pill success">成功写入: {{ allCacheWritten }}</span>
          <span v-if="allCacheFailed !== null" class="cache-count-pill" :class="allCacheFailed > 0 ? 'fail' : 'muted'">失败: {{ allCacheFailed }}</span>
        </div>
        <button type="button" class="alert-close-btn" aria-label="关闭提示" @click="allCacheSuccess = null">
          <X :size="14" />
        </button>
      </div>

      <!-- Cache Refresh Error Banner -->
      <div v-if="allCacheError" class="badbox page-refresh-alert cache-status-banner error" role="alert">
        <div class="alert-content">
          <AlertCircle :size="16" class="alert-ico" />
          <span>{{ allCacheError }}</span>
          <span v-if="allCacheWritten !== null" class="cache-count-pill">已写入: {{ allCacheWritten }}</span>
          <span v-if="allCacheFailed !== null && allCacheFailed > 0" class="cache-count-pill fail">失败: {{ allCacheFailed }}</span>
        </div>
        <div class="alert-actions">
          <button type="button" class="btn btn-sm ghost alert-retry-btn" :disabled="refreshAllCacheBusy" @click="refreshAllCache">重试刷新</button>
          <button type="button" class="alert-close-btn" aria-label="关闭提示" @click="allCacheError = null">
            <X :size="14" />
          </button>
        </div>
      </div>

      <!-- Refresh Alert Banner -->
      <div v-if="refreshError" class="badbox page-refresh-alert" role="alert">
        <div class="alert-content">
          <AlertCircle :size="16" class="alert-ico" />
          <span>{{ refreshError }}</span>
        </div>
        <div class="alert-actions">
          <button type="button" class="btn btn-sm ghost alert-retry-btn" @click="retryRefresh">重试刷新</button>
          <button type="button" class="alert-close-btn" aria-label="关闭提示" @click="refreshError = ''">
            <X :size="14" />
          </button>
        </div>
      </div>

      <!-- Table Section Card -->
      <section class="endpoints-container-card">
        <!-- Filter & Search Toolbar -->
        <div class="endpoints-toolbar">
          <div class="status-tab-group">
            <button
              :class="['filter-tab', { active: filterStatus === 'all' }]"
              @click="filterStatus = 'all'"
            >
              全部接口 <span class="tab-cnt">{{ rows.length }}</span>
            </button>
            <button
              :class="['filter-tab', { active: filterStatus === 'published' }]"
              @click="filterStatus = 'published'"
            >
              已发布 <span class="tab-cnt green">{{ publishedCount }}</span>
            </button>
            <button
              :class="['filter-tab', { active: filterStatus === 'draft' }]"
              @click="filterStatus = 'draft'"
            >
              未发布草稿 <span class="tab-cnt gray">{{ draftCount }}</span>
            </button>
          </div>

          <div class="toolbar-right">
            <UiSelect
              v-model="filterMethod"
              :options="methodOptions"
              size="md"
              style="min-width: 140px"
            />

            <div class="search-input-wrap">
              <Search :size="13" class="search-ico" />
              <input
                v-model="search"
                type="search"
                placeholder="搜索接口名称或路径..."
              />
            </div>
          </div>
        </div>

        <!-- Endpoints Table -->
        <div v-if="loading" class="table-loading">
          <p>正在加载接口列表…</p>
        </div>
        <div v-else-if="filteredRows.length" class="table-scroll-wrap">
          <table class="modern-api-table">
            <thead>
              <tr>
                <th style="min-width: 180px">接口名称</th>
                <th style="min-width: 220px">请求定义 (方式与路径)</th>
                <th style="width: 140px">数据源</th>
                <th style="width: 120px">发布状态</th>
                <th style="width: 110px">返回格式</th>
                <th style="width: 130px">测试状态</th>
                <th style="width: 100px; min-width: 100px; text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="row in filteredRows"
                :key="row.id"
                class="api-table-row"
                @click="openRow(row)"
              >
                <td>
                  <div class="api-name-box">
                    <strong>{{ row.name || '未命名接口' }}</strong>
                  </div>
                </td>
                <td>
                  <div class="api-route-box">
                    <span class="method-tag" :class="row.method.toLowerCase()">{{ row.method }}</span>
                    <code class="path-code">{{ row.path || '—' }}</code>
                  </div>
                </td>
                <td>
                  <span class="datasource-chip">
                    <Database :size="11" class="chip-ico" />
                    <span>{{ row.datasourceName || '默认数据源' }}</span>
                  </span>
                </td>
                <td>
                  <span :class="['status-pill', summaryIsPublished(row) ? 'published' : 'draft']">
                    <span class="dot-indicator"></span>
                    {{ publishLabel(row) }}
                  </span>
                </td>
                <td>
                  <span class="format-badge">{{ formatLabel(row) }}</span>
                </td>
                <td>
                  <div class="test-status-pill">
                    <CheckCircle2 v-if="row.testStatus === 'passed'" :size="13" class="ico-ok" />
                    <XCircle v-else-if="row.testStatus === 'failed'" :size="13" class="ico-danger" />
                    <AlertCircle v-else-if="row.testStatus === 'unknown'" :size="13" class="ico-warn" />
                    <Clock v-else :size="13" class="ico-muted" />
                    <span>{{ statusText(row.testStatus) }}</span>
                  </div>
                </td>
                <td style="text-align: right; white-space: nowrap">
                  <div class="row-actions-group">
                    <button class="row-enter-btn" title="进入编辑配置" @click.stop="openRow(row)">
                      <span>编辑</span>
                      <ArrowRight :size="12" class="btn-arrow" />
                    </button>
                    <button
                      class="row-del-btn"
                      title="删除接口"
                      aria-label="删除接口"
                      @click.stop="promptDeleteEndpoint(row)"
                    >
                      <Trash2 :size="12" />
                      <span>删除</span>
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <!-- Empty state -->
        <div v-else class="table-empty-box">
          <FileCode2 :size="36" class="empty-ico" />
          <h3>{{ search || filterStatus !== 'all' || filterMethod !== 'all' ? '未找到符合条件的接口' : '该应用下暂无接口' }}</h3>
          <p>{{ search || filterStatus !== 'all' || filterMethod !== 'all' ? '请尝试重置筛选或更改搜索词。' : '点击上方「新建接口」开始配置您的第一个 SQL 接口。' }}</p>
          <button
            v-if="!search && filterStatus === 'all' && filterMethod === 'all'"
            class="btn"
            @click="router.push(`/apps/${app.id}/endpoints/new`)"
          >
            <Plus :size="14" /> 立即新建接口
          </button>
          <button
            v-else
            class="btn ghost btn-sm"
            @click="search = ''; filterStatus = 'all'; filterMethod = 'all'"
          >
            重置筛选条件
          </button>
        </div>
      </section>
    </template>

    <!-- Confirm Delete App Modal Dialog -->
    <div v-if="appToDelete" class="modal-shade confirm-modal-shade" @click.self="cancelDeleteApp">
      <section class="modal-dialog confirm-dialog" role="dialog" aria-modal="true" aria-label="确认删除应用">
        <div class="confirm-dialog-header">
          <div class="confirm-icon-wrap danger">
            <AlertTriangle :size="20" />
          </div>
          <div class="confirm-title-box">
            <h3 class="confirm-title">确认删除应用</h3>
            <span class="confirm-sub">高危操作：此操作不可撤销</span>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" :disabled="deletingApp" @click="cancelDeleteApp">
            <X :size="16" />
          </button>
        </div>

        <div class="confirm-dialog-body">
          <p class="confirm-dialog-text">
            确定删除应用 <strong>「{{ appToDelete.name }}」</strong>（<code>{{ appToDelete.code }}</code>）？
          </p>
          <p class="del-scope-note">
            此操作不可撤销。仅允许删除当前没有接口的应用；删除后将移除该应用的 SQL 资产与历史版本修订；业务数据库数据、共享数据源与历史调用日志将保留。
          </p>
          <p v-if="appToDelete.endpointCount" class="del-warn-note">
            ⚠️ 注意：该应用当前仍有 <strong>{{ appToDelete.endpointCount }}</strong> 个接口，请先删除所有接口后再删除应用。
          </p>
          <p v-if="deleteAppError" class="badbox del-error" role="alert">{{ deleteAppError }}</p>
        </div>

        <div class="confirm-dialog-footer">
          <button type="button" class="btn ghost btn-sm" :disabled="deletingApp" @click="cancelDeleteApp">
            取消
          </button>
          <button
            type="button"
            class="btn btn-sm danger"
            :disabled="deletingApp || appToDelete.endpointCount > 0"
            @click="confirmDeleteApp"
          >
            {{ deletingApp ? '删除中…' : '确认删除' }}
          </button>
        </div>
      </section>
    </div>

    <!-- Confirm Delete Endpoint Modal Dialog -->
    <div v-if="endpointToDelete" class="modal-shade confirm-modal-shade" @click.self="cancelDeleteEndpoint">
      <section class="modal-dialog confirm-dialog" role="dialog" aria-modal="true" aria-label="确认删除接口">
        <div class="confirm-dialog-header">
          <div class="confirm-icon-wrap danger">
            <AlertTriangle :size="20" />
          </div>
          <div class="confirm-title-box">
            <h3 class="confirm-title">确认删除接口</h3>
            <span class="confirm-sub">此操作不可撤销</span>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" :disabled="deletingEndpoint" @click="cancelDeleteEndpoint">
            <X :size="16" />
          </button>
        </div>

        <div class="confirm-dialog-body">
          <p class="confirm-dialog-text">
            确定删除接口 <strong>「{{ endpointToDelete.name || '未命名接口' }}」</strong>？
          </p>
          <div class="target-endpoint-spec">
            <span class="method-tag" :class="endpointToDelete.method.toLowerCase()">{{ endpointToDelete.method }}</span>
            <code class="path-code">{{ endpointToDelete.path || '—' }}</code>
          </div>
          <p v-if="summaryIsPublished(endpointToDelete)" class="del-warn-note">
            ⚠️ 该接口当前处于线上运行状态，删除后将立即下线并停止后续新请求调用（已捕获执行快照的在途请求可继续完成）。
          </p>
          <p class="del-scope-note">
            此操作不可撤销，接口草稿与历史版本配置将被移除；历史调用日志将保留。
          </p>
          <p v-if="deleteEndpointError" class="badbox del-error" role="alert">{{ deleteEndpointError }}</p>
        </div>

        <div class="confirm-dialog-footer">
          <button type="button" class="btn ghost btn-sm" :disabled="deletingEndpoint" @click="cancelDeleteEndpoint">
            取消
          </button>
          <button
            type="button"
            class="btn btn-sm danger"
            :disabled="deletingEndpoint"
            @click="confirmDeleteEndpoint"
          >
            {{ deletingEndpoint ? '删除中…' : '确认删除' }}
          </button>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.app-apis-page {
  width: 100%;
  margin: 0;
}

/* Breadcrumb */
.app-crumb-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;
  font-size: 13px;
  color: #64748b;
}

.crumb-back-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: none;
  background: transparent;
  color: #0052d9;
  cursor: pointer;
  padding: 0;
  font-size: 13px;
  font-weight: 500;
}

.crumb-back-btn:hover {
  text-decoration: underline;
}

.crumb-sep {
  color: #cbd5e1;
}

.crumb-current {
  color: #1e293b;
  font-weight: 600;
}

.crumb-code-pill {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 11px;
  color: #475569;
  background: #f1f5f9;
  padding: 1px 6px;
  border-radius: 4px;
}

/* Hero Card */
.app-hero-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  padding: 18px 24px;
  margin-bottom: 18px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  flex-wrap: wrap;
}

.hero-main-info {
  display: flex;
  align-items: center;
  gap: 16px;
}

.hero-avatar-box {
  width: 44px;
  height: 44px;
  border-radius: 10px;
  background: #eff6ff;
  color: #0052d9;
  border: 1px solid #dbeafe;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.hero-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.hero-title-row h1 {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
  color: #0f172a;
}

.app-code-badge {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 11.5px;
  color: #475569;
  background: #f1f5f9;
  padding: 2px 8px;
  border-radius: 4px;
  font-weight: 500;
}

.hero-desc {
  margin: 4px 0 0;
  font-size: 13px;
  color: #64748b;
  max-width: 620px;
  line-height: 1.5;
}

.hero-action-buttons {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  justify-content: flex-end;
}

.delete-blocked-hint {
  flex-basis: 100%;
  text-align: right;
  color: #b45309;
  font-size: 12px;
}

/* Endpoints Container Card */
.endpoints-container-card {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  overflow: hidden;
}

/* Toolbar */
.endpoints-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 12px 18px;
  border-bottom: 1px solid #eef2f7;
  background: #fcfdfe;
  flex-wrap: wrap;
}

.status-tab-group {
  display: flex;
  align-items: center;
  gap: 6px;
}

.filter-tab {
  border: 1px solid transparent;
  background: transparent;
  padding: 6px 12px;
  border-radius: 6px;
  font-size: 13px;
  color: #64748b;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-weight: 500;
  transition: all 0.15s;
}

.filter-tab:hover {
  background: #f1f5f9;
  color: #1e293b;
}

.filter-tab.active {
  background: #eff6ff;
  border-color: #bfdbfe;
  color: #0052d9;
  font-weight: 600;
}

.tab-cnt {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 10px;
  background: #e2e8f0;
  color: #475569;
}

.tab-cnt.green {
  background: #dcfce7;
  color: #15803d;
}

.tab-cnt.gray {
  background: #f1f5f9;
  color: #64748b;
}

.toolbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
}

.method-filter-select {
  padding: 6px 10px;
  font-size: 12.5px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
  color: #334155;
  outline: none;
}

.search-input-wrap {
  position: relative;
  display: flex;
  align-items: center;
}

.search-input-wrap .search-ico {
  position: absolute;
  left: 9px;
  color: #94a3b8;
  pointer-events: none;
}

.search-input-wrap input {
  padding: 6px 10px 6px 28px;
  font-size: 12.5px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  width: 200px;
  outline: none;
  transition: all 0.15s;
}

.search-input-wrap input:focus {
  border-color: #0052d9;
  width: 240px;
}

/* Modern API Table */
.table-scroll-wrap {
  overflow-x: auto;
}

.modern-api-table {
  width: 100%;
  min-width: 800px;
  border-collapse: collapse;
  font-size: 13.5px;
}

.modern-api-table th {
  text-align: left;
  padding: 12px 16px;
  font-size: 12px;
  font-weight: 600;
  color: #64748b;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
}

.modern-api-table td {
  padding: 14px 16px;
  border-bottom: 1px solid #f1f5f9;
  color: #1e293b;
  vertical-align: middle;
}

.api-table-row {
  cursor: pointer;
  transition: background 0.15s;
}

.api-table-row:hover {
  background: #f8fbff;
}

.api-name-box strong {
  font-size: 13.5px;
  font-weight: 600;
  color: #0f172a;
}

.api-route-box {
  display: flex;
  align-items: center;
  gap: 8px;
}

.method-tag {
  font-size: 10px;
  font-weight: 700;
  padding: 2px 6px;
  border-radius: 4px;
  text-transform: uppercase;
  flex-shrink: 0;
}

.method-tag.get {
  background: #e0f2fe;
  color: #0369a1;
}

.method-tag.post {
  background: #eff6ff;
  color: #0052d9;
}

.method-tag.put {
  background: #fef3c7;
  color: #b45309;
}

.method-tag.delete {
  background: #fee2e2;
  color: #b91c1c;
}

.path-code {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 12px;
  color: #334155;
  background: #f1f5f9;
  padding: 2px 6px;
  border-radius: 4px;
}

.datasource-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: #475569;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  padding: 2px 8px;
  border-radius: 4px;
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 500;
  padding: 3px 8px;
  border-radius: 12px;
}

.status-pill.published {
  background: #dcfce7;
  color: #15803d;
}

.status-pill.draft {
  background: #f1f5f9;
  color: #64748b;
}

.status-pill .dot-indicator {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.format-badge {
  font-size: 11.5px;
  color: #64748b;
  background: #f1f5f9;
  padding: 2px 6px;
  border-radius: 4px;
}

.test-status-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: #475569;
}

.ico-ok { color: #16a34a; }
.ico-danger { color: #dc2626; }
.ico-warn { color: #d97706; }
.ico-muted { color: #94a3b8; }

.row-enter-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  white-space: nowrap;
  border: 1px solid #dbeafe;
  background: #eff6ff;
  color: #0052d9;
  padding: 5px 12px;
  border-radius: 6px;
  font-size: 12.5px;
  font-weight: 550;
  cursor: pointer;
  transition: all 0.18s ease;
  line-height: 1.4;
  flex-shrink: 0;
}

.row-enter-btn:hover {
  background: #0052d9;
  color: #ffffff;
  border-color: #0052d9;
  box-shadow: 0 2px 8px rgba(0, 82, 217, 0.22);
}

.row-enter-btn .btn-arrow {
  transition: transform 0.18s ease;
  flex-shrink: 0;
}

.row-enter-btn:hover .btn-arrow {
  transform: translateX(2px);
}

/* Empty & Loading */
.table-empty-box {
  padding: 50px 20px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
}

.empty-ico {
  color: #94a3b8;
}

.table-empty-box h3 {
  margin: 0;
  font-size: 15px;
  color: #1e293b;
}

.table-empty-box p {
  margin: 0;
  font-size: 13px;
  color: #64748b;
}

.table-loading {
  padding: 40px;
  text-align: center;
  color: #64748b;
  font-size: 13px;
}

/* Delete Buttons & Group */
.btn-del-app {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.btn-del-app:disabled {
  cursor: not-allowed;
  opacity: 0.65;
}

.row-actions-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.row-del-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 1px solid #fee2e2;
  background: #fff5f5;
  color: #dc2626;
  cursor: pointer;
  padding: 4px 8px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 500;
  transition: all 0.15s ease;
}

.row-del-btn:hover {
  background: #fee2e2;
  color: #b91c1c;
}

/* Page Refresh Alert */
.page-refresh-alert {
  margin: 14px 0 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
}

.alert-content {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}

.alert-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.alert-retry-btn {
  padding: 3px 8px;
  font-size: 12px;
  height: auto;
}

.alert-close-btn {
  border: none;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  padding: 2px;
  display: grid;
  place-items: center;
  border-radius: 4px;
}

.alert-close-btn:hover {
  color: #64748b;
  background: rgba(0, 0, 0, 0.05);
}

/* Modal Dialogs */
.modal-shade {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(2px);
  display: grid;
  place-items: center;
  z-index: 999;
}

.modal-dialog {
  background: #ffffff;
  border-radius: 12px;
  box-shadow: 0 20px 25px -5px rgba(0, 0, 0, 0.1), 0 10px 10px -5px rgba(0, 0, 0, 0.04);
  max-width: 480px;
  width: 90%;
  overflow: hidden;
  border: 1px solid #e2e8f0;
}

.confirm-dialog-header {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 18px 20px 12px;
}

.confirm-icon-wrap {
  width: 38px;
  height: 38px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.confirm-icon-wrap.danger {
  background: #fee2e2;
  color: #dc2626;
}

.confirm-title-box {
  flex: 1;
}

.confirm-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: #0f172a;
}

.confirm-sub {
  font-size: 12px;
  color: #dc2626;
  font-weight: 500;
}

.dialog-close-btn {
  border: none;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  padding: 4px;
  border-radius: 4px;
}

.dialog-close-btn:hover:not(:disabled) {
  color: #475569;
  background: #f1f5f9;
}

.confirm-dialog-body {
  padding: 0 20px 18px;
}

.confirm-dialog-text {
  margin: 0;
  font-size: 13.5px;
  color: #334155;
  line-height: 1.5;
}

.target-endpoint-spec {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  padding: 4px 8px;
  border-radius: 6px;
  margin: 8px 0;
}

.del-scope-note {
  margin: 8px 0 0;
  font-size: 12.5px;
  color: #475569;
  line-height: 1.5;
}

.del-warn-note {
  margin-top: 8px;
  font-size: 12px;
  color: #b45309;
  background: #fffbeb;
  border: 1px solid #fef3c7;
  padding: 8px 10px;
  border-radius: 6px;
  line-height: 1.5;
}

.del-error {
  margin-top: 10px;
}

.confirm-dialog-footer {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  padding: 12px 20px;
  background: #f8fafc;
  border-top: 1px solid #f1f5f9;
}

/* Cache Status Banners */
.cache-status-banner.success {
  margin: 14px 0 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  background: #f0fdf4;
  border: 1px solid #dcfce7;
  color: #16a34a;
  border-radius: 6px;
}

.cache-status-banner .alert-ico {
  flex-shrink: 0;
}

.cache-count-pill {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  border-radius: 10px;
  font-size: 11.5px;
  font-weight: 500;
  background: #e2e8f0;
  color: #475569;
  margin-left: 6px;
}

.cache-count-pill.success {
  background: #dcfce7;
  color: #15803d;
}

.cache-count-pill.fail {
  background: #fee2e2;
  color: #b91c1c;
}

.cache-count-pill.muted {
  background: #f1f5f9;
  color: #64748b;
}
</style>
