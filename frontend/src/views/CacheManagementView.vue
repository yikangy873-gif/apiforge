<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { AlertCircle, CheckCircle2, Database, Info, Loader2, RefreshCw, Search, Server } from 'lucide-vue-next'
import * as api from '../api/client'
import type { App, EndpointSummary } from '../types'
import type { PublishedRouteCacheStatus } from '../api/client'

type CacheFilter = 'all' | 'cached' | 'uncached'
type CacheRow = EndpointSummary & { appName: string; appCode: string }

const apps = ref<App[]>([])
const rows = ref<CacheRow[]>([])
const status = ref<PublishedRouteCacheStatus | null>(null)
const loading = ref(true)
const statusLoading = ref(true)
const error = ref('')
const statusError = ref('')
const search = ref('')
const appFilter = ref('all')
const cacheFilter = ref<CacheFilter>('all')
const selectedIds = ref(new Set<string>())
const rowState = ref<Record<string, 'cached' | 'uncached'>>({})
const busyAction = ref('')
const notice = ref('')

const publishedRows = computed(() => rows.value.filter(row => Boolean(row.published)))
const filteredRows = computed(() => {
  const query = search.value.trim().toLowerCase()
  return publishedRows.value.filter(row => {
    if (appFilter.value !== 'all' && row.appId !== appFilter.value) return false
    if (query && ![row.name, row.path, row.appName, row.appCode].some(value => value.toLowerCase().includes(query))) return false
    if (cacheFilter.value !== 'all' && cacheState(row) !== cacheFilter.value) return false
    return true
  })
})
const selectedRows = computed(() => publishedRows.value.filter(row => selectedIds.value.has(row.id)))
const allVisibleSelected = computed(() => filteredRows.value.length > 0 && filteredRows.value.every(row => selectedIds.value.has(row.id)))
const healthy = computed(() => status.value?.healthy === true)
const hitRate = computed(() => {
  const hits = Number(status.value?.hits || 0)
  const misses = Number(status.value?.misses || 0)
  const total = hits + misses
  return total > 0 ? `${((hits / total) * 100).toFixed(1)}%` : '暂无数据'
})
const latestRefresh = computed(() => formatRefreshTime(status.value?.lastRebuildAt))

function cacheState(row: CacheRow): 'cached' | 'uncached' {
  return rowState.value[row.id] || (healthy.value ? 'cached' : 'uncached')
}

function formatRefreshTime(value?: string | null): string {
  if (!value) return '暂无记录'
  const time = Date.parse(value)
  if (!Number.isFinite(time)) return '暂无记录'
  const diff = Math.max(0, Date.now() - time)
  const minutes = Math.floor(diff / 60000)
  if (minutes < 1) return '刚刚'
  if (minutes < 60) return `${minutes} 分钟前`
  const hours = Math.floor(minutes / 60)
  if (hours < 24) return `${hours} 小时前`
  return new Date(time).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
}

async function loadStatus() {
  statusLoading.value = true
  statusError.value = ''
  try {
    status.value = await api.getPublishedRouteCacheStatus()
  } catch (err) {
    status.value = null
    statusError.value = err instanceof Error ? err.message : '缓存状态加载失败'
  } finally {
    statusLoading.value = false
  }
}

async function loadRows() {
  loading.value = true
  error.value = ''
  try {
    const appList = await api.listApps()
    apps.value = appList
    const results = await Promise.all(appList.map(async app => {
      const endpoints = await api.listEndpoints(app.id)
      return endpoints.map(endpoint => ({ ...endpoint, appName: app.name, appCode: app.code }))
    }))
    rows.value = results.flat()
  } catch (err) {
    rows.value = []
    error.value = err instanceof Error ? err.message : '接口缓存列表加载失败'
  } finally {
    loading.value = false
  }
}

async function reload() {
  await Promise.all([loadRows(), loadStatus()])
}

function toggleRow(id: string, checked: boolean) {
  const next = new Set(selectedIds.value)
  if (checked) next.add(id)
  else next.delete(id)
  selectedIds.value = next
}

function toggleAll(checked: boolean) {
  const next = new Set(selectedIds.value)
  filteredRows.value.forEach(row => checked ? next.add(row.id) : next.delete(row.id))
  selectedIds.value = next
}

async function refreshRow(row: CacheRow) {
  if (busyAction.value) return
  busyAction.value = `row:${row.id}`
  notice.value = ''
  try {
    const result = await api.refreshEndpointCache(row.appId, row.id)
    if (!result.cacheReady) throw new Error(result.message || '接口缓存未就绪')
    rowState.value = { ...rowState.value, [row.id]: 'cached' }
    notice.value = `接口「${row.name}」缓存已刷新`
    await loadStatus()
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '接口缓存刷新失败'
  } finally {
    busyAction.value = ''
  }
}

async function refreshSelected() {
  if (busyAction.value || selectedRows.value.length === 0) return
  busyAction.value = 'selected'
  notice.value = ''
  let success = 0
  let failed = 0
  try {
    for (const row of selectedRows.value) {
      try {
        const result = await api.refreshEndpointCache(row.appId, row.id)
        if (!result.cacheReady) throw new Error(result.message || '缓存未就绪')
        rowState.value = { ...rowState.value, [row.id]: 'cached' }
        success++
      } catch {
        failed++
      }
    }
    notice.value = `已刷新 ${success} 个接口${failed ? `，失败 ${failed} 个` : ''}`
    await loadStatus()
  } finally {
    busyAction.value = ''
  }
}

async function refreshAll() {
  if (busyAction.value) return
  busyAction.value = 'all'
  notice.value = ''
  try {
    const result = await api.refreshAllPublishedRouteCache()
    if (!result.cacheReady) throw new Error(result.message || `全量刷新失败，写入 ${result.written} 个，失败 ${result.failed} 个`)
    rowState.value = Object.fromEntries(publishedRows.value.map(row => [row.id, 'cached']))
    selectedIds.value = new Set()
    notice.value = result.message || `全部缓存已刷新，成功写入 ${result.written} 个`
    await loadStatus()
  } catch (err) {
    notice.value = err instanceof Error ? err.message : '全量缓存刷新失败'
  } finally {
    busyAction.value = ''
  }
}

defineExpose({
  apps,
  rows,
  publishedRows,
  filteredRows,
  selectedRows,
  status,
  hitRate,
  latestRefresh,
  search,
  appFilter,
  cacheFilter,
  refreshRow,
  refreshSelected,
  refreshAll,
  reload,
})

onMounted(reload)
</script>

<template>
  <div class="cache-page">
    <nav class="cache-crumb"><span>接口管理</span><span>/</span><strong>缓存管理</strong></nav>

    <section class="cache-summary-card">
      <div class="cache-summary-title">
        <div class="cache-summary-icon"><Database :size="22" /></div>
        <div>
          <h1>接口缓存管理</h1>
          <p>按应用和接口筛选已发布接口，集中刷新配置缓存。</p>
        </div>
      </div>
      <div class="cache-summary-stat"><span>缓存状态</span><strong :class="healthy ? 'healthy' : 'unhealthy'"><i></i>{{ statusLoading ? '检查中' : healthy ? '健康' : '待恢复' }}</strong><small>{{ statusError || (healthy ? '缓存服务运行正常' : '请先刷新缓存') }}</small></div>
      <div class="cache-summary-stat"><span>已发布接口</span><strong>{{ publishedRows.length }}</strong><small>当前可调用接口总数</small></div>
      <div class="cache-summary-stat"><span>累计命中率</span><strong>{{ hitRate }}</strong><small>自服务启动以来统计</small></div>
      <div class="cache-summary-stat"><span>最近刷新</span><strong>{{ latestRefresh }}</strong><small>全量缓存最近完成时间</small></div>
    </section>

    <div v-if="notice" class="cache-notice" role="status"><CheckCircle2 :size="15" />{{ notice }}</div>
    <div v-if="error || statusError" class="cache-error" role="alert"><AlertCircle :size="15" /><span>{{ error || statusError }}</span><button type="button" @click="reload">重试</button></div>

    <section class="cache-toolbar-card">
      <select v-model="appFilter" aria-label="按应用筛选"><option value="all">全部应用</option><option v-for="app in apps" :key="app.id" :value="app.id">{{ app.name }}</option></select>
      <label class="cache-search"><Search :size="14" /><input v-model="search" type="search" placeholder="搜索接口名称或路径" /></label>
      <select v-model="cacheFilter" aria-label="按缓存状态筛选"><option value="all">全部状态</option><option value="cached">已缓存</option><option value="uncached">待刷新</option></select>
      <button type="button" class="btn line" :disabled="!selectedRows.length || !!busyAction" @click="refreshSelected"><Loader2 v-if="busyAction === 'selected'" :size="14" class="spin" /><RefreshCw v-else :size="14" />刷新选中</button>
      <button type="button" class="btn btn-primary" :disabled="!!busyAction" @click="refreshAll"><Loader2 v-if="busyAction === 'all'" :size="14" class="spin" /><RefreshCw v-else :size="14" />刷新全部缓存</button>
    </section>

    <section class="cache-table-card">
      <div v-if="loading" class="cache-empty">正在加载已发布接口…</div>
      <div v-else-if="!filteredRows.length" class="cache-empty"><Server :size="32" /><strong>暂无符合条件的已发布接口</strong><span>调整筛选条件后重试。</span></div>
      <table v-else class="cache-table">
        <thead><tr><th><input type="checkbox" :checked="allVisibleSelected" aria-label="全选当前列表" @change="toggleAll(($event.target as HTMLInputElement).checked)" /></th><th>应用</th><th>接口名称</th><th>请求路径</th><th>发布状态</th><th>缓存状态</th><th>最近刷新</th><th>操作</th></tr></thead>
        <tbody><tr v-for="row in filteredRows" :key="row.id"><td><input type="checkbox" :checked="selectedIds.has(row.id)" :aria-label="`选择${row.name}`" @change="toggleRow(row.id, ($event.target as HTMLInputElement).checked)" /></td><td><strong>{{ row.appName }}</strong><small>{{ row.appCode }}</small></td><td>{{ row.name || '未命名接口' }}</td><td><span class="method-tag">{{ row.method }}</span><code>{{ row.path }}</code></td><td><span class="status-pill published"><i></i>已发布</span></td><td><span :class="['status-pill', cacheState(row) === 'cached' ? 'cached' : 'uncached']"><i></i>{{ cacheState(row) === 'cached' ? '已缓存' : '待刷新' }}</span></td><td>{{ latestRefresh }}</td><td><button type="button" class="row-refresh" :disabled="!!busyAction" @click="refreshRow(row)"><Loader2 v-if="busyAction === `row:${row.id}`" :size="13" class="spin" /><RefreshCw v-else :size="13" />刷新</button></td></tr></tbody>
      </table>
      <div v-if="!loading && filteredRows.length" class="cache-table-footer"><label><input type="checkbox" :checked="allVisibleSelected" @change="toggleAll(($event.target as HTMLInputElement).checked)" /> 全选</label><span><Info :size="14" />刷新仅更新接口 SQL 配置快照，不影响业务数据查询。</span><span>共 {{ filteredRows.length }} 个已发布接口</span></div>
    </section>
  </div>
</template>

<style scoped>
.cache-page { min-height: 100%; padding: 22px 28px 36px; background: #f1f5f9; color: #14213d; }
.cache-crumb { display: flex; gap: 9px; align-items: center; color: #64748b; font-size: 13px; margin: 2px 0 18px; }
.cache-crumb strong { color: #1e293b; }
.cache-summary-card, .cache-toolbar-card, .cache-table-card { background: #fff; border: 1px solid #e2e8f0; border-radius: 14px; box-shadow: 0 5px 18px rgba(30, 64, 175, .06); }
.cache-summary-card { display: grid; grid-template-columns: minmax(300px, 1.7fr) repeat(4, minmax(135px, 1fr)); gap: 18px; padding: 24px 26px; align-items: center; }
.cache-summary-title { display: flex; gap: 16px; align-items: center; }
.cache-summary-icon { width: 54px; height: 54px; display: grid; place-items: center; border-radius: 15px; color: #2563eb; background: #eff6ff; }
h1 { margin: 0; font-size: 24px; letter-spacing: -.02em; }
.cache-summary-title p { margin: 7px 0 0; color: #71829d; font-size: 13px; }
.cache-summary-stat { border-left: 1px solid #e2e8f0; padding-left: 20px; min-height: 65px; }
.cache-summary-stat span, .cache-summary-stat small { display: block; color: #64748b; font-size: 12px; }
.cache-summary-stat strong { display: block; margin: 7px 0 4px; font-size: 24px; white-space: nowrap; color: #14213d; }
.cache-summary-stat strong.healthy { color: #16a34a; }.cache-summary-stat strong.unhealthy { color: #d97706; }
.cache-summary-stat strong i, .status-pill i { display: inline-block; width: 7px; height: 7px; border-radius: 50%; margin-right: 7px; background: currentColor; vertical-align: middle; }
.cache-toolbar-card { display: flex; gap: 12px; align-items: center; margin-top: 20px; padding: 16px 20px; }
select, .cache-search { height: 38px; border: 1px solid #dbe4ef; border-radius: 8px; background: #fff; color: #334155; padding: 0 12px; font-size: 13px; }
.cache-search { display: flex; gap: 7px; align-items: center; width: 320px; color: #94a3b8; }.cache-search input { border: 0; outline: 0; width: 100%; font-size: 13px; }
.cache-toolbar-card .btn:first-of-type { margin-left: auto; }.btn { height: 38px; border-radius: 8px; padding: 0 14px; display: inline-flex; align-items: center; gap: 7px; font-size: 13px; cursor: pointer; border: 1px solid #dbe4ef; background: #fff; color: #2563eb; }.btn-primary { color: #fff; border-color: #2563eb; background: #2563eb; }.btn:disabled, .row-refresh:disabled { opacity: .55; cursor: not-allowed; }
.cache-notice, .cache-error { margin-top: 14px; padding: 10px 14px; border-radius: 8px; display: flex; align-items: center; gap: 8px; font-size: 13px; }.cache-notice { color: #15803d; background: #f0fdf4; }.cache-error { color: #b91c1c; background: #fef2f2; }.cache-error button { margin-left: auto; border: 0; background: transparent; color: inherit; cursor: pointer; }
.cache-table-card { margin-top: 16px; overflow: hidden; }.cache-table { width: 100%; border-collapse: collapse; font-size: 13px; }.cache-table th { height: 48px; background: #f8fafc; color: #64748b; text-align: left; font-weight: 600; }.cache-table th, .cache-table td { padding: 0 18px; border-bottom: 1px solid #eef2f7; }.cache-table td { height: 62px; color: #334155; }.cache-table td strong, .cache-table td small { display: block; }.cache-table td small { color: #94a3b8; font-size: 11px; margin-top: 3px; }.cache-table code { margin-left: 8px; color: #64748b; }.method-tag { padding: 4px 7px; border-radius: 5px; background: #eff6ff; color: #2563eb; font-size: 11px; font-weight: 700; }.status-pill { display: inline-flex; align-items: center; padding: 5px 9px; border-radius: 999px; font-size: 12px; }.status-pill.published, .status-pill.cached { color: #15803d; background: #dcfce7; }.status-pill.uncached { color: #b45309; background: #fef3c7; }.row-refresh { display: inline-flex; align-items: center; gap: 5px; height: 30px; padding: 0 10px; color: #2563eb; border: 1px solid #bfdbfe; background: #fff; border-radius: 7px; cursor: pointer; }.cache-table-footer { min-height: 56px; display: flex; align-items: center; gap: 24px; padding: 0 18px; color: #64748b; font-size: 12px; }.cache-table-footer label { display: flex; align-items: center; gap: 6px; }.cache-table-footer span:nth-child(2) { flex: 1; display: flex; align-items: center; gap: 5px; }.cache-empty { min-height: 260px; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 8px; color: #94a3b8; }.cache-empty strong { color: #64748b; }.spin { animation: spin 1s linear infinite; } @keyframes spin { to { transform: rotate(360deg); } }
@media (max-width: 1100px) { .cache-summary-card { grid-template-columns: repeat(2, 1fr); }.cache-summary-title { grid-column: 1 / -1; }.cache-summary-stat { border-left: 0; padding-left: 0; }.cache-toolbar-card { flex-wrap: wrap; }.cache-search { flex: 1; min-width: 220px; }.cache-table { min-width: 980px; }.cache-table-card { overflow-x: auto; } }
</style>
