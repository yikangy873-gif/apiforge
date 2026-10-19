<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { AlertCircle, CheckCircle2, DatabaseZap, Info, Loader2, RefreshCw, Search, Server } from 'lucide-vue-next'
import * as api from '../api/client'
import type { App, EndpointSummary } from '../types'
import type { PublishedRouteCacheStatus } from '../api/client'
import UiPagination from '../components/UiPagination.vue'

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

const currentPage = ref(1)
const pageSize = ref(10)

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

const totalPages = computed(() => Math.max(1, Math.ceil(filteredRows.value.length / pageSize.value)))

const pagedRows = computed(() => {
  const start = (currentPage.value - 1) * pageSize.value
  return filteredRows.value.slice(start, start + pageSize.value)
})

watch([appFilter, cacheFilter, search], () => {
  currentPage.value = 1
})

watch([filteredRows, pageSize], () => {
  if (currentPage.value > totalPages.value) {
    currentPage.value = totalPages.value
  }
})

const selectedRows = computed(() => publishedRows.value.filter(row => selectedIds.value.has(row.id)))
const allVisibleSelected = computed(() => pagedRows.value.length > 0 && pagedRows.value.every(row => selectedIds.value.has(row.id)))
const healthy = computed(() => status.value?.healthy === true)
const hitRate = computed(() => {
  const hits = Number(status.value?.hits || 0)
  const misses = Number(status.value?.misses || 0)
  const total = hits + misses
  return total > 0 ? `${((hits / total) * 100).toFixed(1)}%` : '暂无数据'
})
const latestRefresh = computed(() => {
  const timestamps = filteredRows.value
    .map(row => row.cacheRefreshedAt)
    .filter((value): value is string => Boolean(value))
    .sort((left, right) => Date.parse(right) - Date.parse(left))
  return formatRefreshTime(timestamps[0])
})

function refreshTimeFor(row?: CacheRow): string {
  return row?.cacheRefreshedAt || ''
}

function formatVersion(value?: number | null): string {
  return typeof value === 'number' && Number.isInteger(value) && value > 0 ? `v${value}` : '暂无'
}

function publishedVersionFor(row?: CacheRow): string {
  return formatVersion(row?.publishedRevisionNumber)
}

function cachedVersionFor(row?: CacheRow): string {
  return formatVersion(row?.cacheRevisionNumber)
}

function cacheVersionMismatch(row?: CacheRow): boolean {
  return typeof row?.publishedRevisionNumber === 'number'
    && typeof row?.cacheRevisionNumber === 'number'
    && row.publishedRevisionNumber !== row.cacheRevisionNumber
}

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
  pagedRows.value.forEach(row => checked ? next.add(row.id) : next.delete(row.id))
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
    await reload()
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
    await reload()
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
    await reload()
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
  pagedRows,
  selectedRows,
  status,
  hitRate,
  latestRefresh,
  refreshTimeFor,
  formatRefreshTime,
  publishedVersionFor,
  cachedVersionFor,
  cacheVersionMismatch,
  search,
  appFilter,
  cacheFilter,
  currentPage,
  pageSize,
  totalPages,
  refreshRow,
  refreshSelected,
  refreshAll,
  reload,
})

onMounted(reload)
</script>

<template>
  <div class="cache-management-page">
    <!-- Breadcrumb -->
    <nav class="cache-crumb">
      <span>接口管理</span>
      <span class="crumb-sep">/</span>
      <span class="crumb-current">缓存管理</span>
    </nav>

    <!-- Page Hero Banner -->
    <header class="page-hero">
      <div class="hero-left">
        <div class="hero-title-row">
          <div class="hero-badge-icon">
            <DatabaseZap :size="20" />
          </div>
          <div>
            <h1>接口缓存管理</h1>
            <p class="hero-sub">按应用和接口筛选已发布接口，集中刷新配置快照缓存。业务数据仍由配置的数据源实时查询。</p>
          </div>
        </div>
      </div>
    </header>

    <!-- Stats Overview Bar -->
    <div class="stats-overview-bar">
      <div class="stat-item">
        <span class="stat-label">缓存状态</span>
        <span class="stat-num" :class="healthy ? 'color-green' : 'color-amber'">
          <span class="status-dot" :class="healthy ? 'healthy' : 'unhealthy'"></span>
          {{ statusLoading ? '检查中' : healthy ? '健康' : '待恢复' }}
        </span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">已发布接口</span>
        <span class="stat-num">{{ publishedRows.length }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">累计命中率</span>
        <span class="stat-num color-blue">{{ hitRate }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">最近刷新</span>
        <span class="stat-num color-slate">{{ latestRefresh }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item stat-badges-group">
        <span class="stat-badge verify" :title="statusError || (healthy ? '缓存服务运行正常' : '请先刷新缓存')">
          <Info :size="12" /> {{ statusError || (healthy ? '缓存服务运行正常' : '请先刷新缓存') }}
        </span>
        <span class="stat-badge refresh-time" title="当前已发布接口最近一次缓存刷新时间">
          接口缓存最近完成时间
        </span>
      </div>
    </div>

    <!-- Notice / Error Banner -->
    <div v-if="notice" class="cache-notice" role="status">
      <CheckCircle2 :size="15" />
      <span>{{ notice }}</span>
    </div>
    <div v-if="error || statusError" class="badbox cache-error" role="alert">
      <AlertCircle :size="15" />
      <span>{{ error || statusError }}</span>
      <button type="button" class="linkish" @click="reload">重试</button>
    </div>

    <!-- Table Section Card -->
    <section class="cache-table-card">
      <div class="cache-toolbar">
        <div class="toolbar-left">
          <select v-model="appFilter" class="toolbar-select" aria-label="按应用筛选">
            <option value="all">全部应用</option>
            <option v-for="app in apps" :key="app.id" :value="app.id">{{ app.name }}</option>
          </select>
          <div class="search-input-wrap">
            <Search :size="14" class="search-ico" />
            <input v-model="search" type="search" placeholder="搜索接口名称或路径" />
          </div>
          <select v-model="cacheFilter" class="toolbar-select" aria-label="按缓存状态筛选">
            <option value="all">全部状态</option>
            <option value="cached">已缓存</option>
            <option value="uncached">待刷新</option>
          </select>
        </div>
        <div class="toolbar-right">
          <button
            type="button"
            class="btn line btn-sm"
            :disabled="!selectedRows.length || !!busyAction"
            @click="refreshSelected"
          >
            <Loader2 v-if="busyAction === 'selected'" :size="13" class="spin" />
            <RefreshCw v-else :size="13" />
            <span>刷新选中</span>
          </button>
          <button
            type="button"
            class="btn btn-primary btn-sm"
            :disabled="!!busyAction"
            @click="refreshAll"
          >
            <Loader2 v-if="busyAction === 'all'" :size="13" class="spin" />
            <RefreshCw v-else :size="13" />
            <span>刷新全部缓存</span>
          </button>
        </div>
      </div>

      <div v-if="loading" class="cache-empty">正在加载已发布接口…</div>
      <div v-else-if="!filteredRows.length" class="cache-empty">
        <Server :size="32" class="empty-ico" />
        <strong>暂无符合条件的已发布接口</strong>
        <span>调整筛选条件后重试。</span>
      </div>
      <div v-else class="table-scroll">
        <table class="cache-table">
          <thead>
            <tr>
              <th style="width: 44px">
                <input
                  type="checkbox"
                  :checked="allVisibleSelected"
                  aria-label="全选当前列表"
                  @change="toggleAll(($event.target as HTMLInputElement).checked)"
                />
              </th>
              <th>应用</th>
              <th>接口名称</th>
              <th>请求路径</th>
              <th>发布状态</th>
              <th>缓存状态</th>
              <th>最近刷新</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in pagedRows" :key="row.id">
              <td>
                <input
                  type="checkbox"
                  :checked="selectedIds.has(row.id)"
                  :aria-label="`选择${row.name}`"
                  @change="toggleRow(row.id, ($event.target as HTMLInputElement).checked)"
                />
              </td>
              <td>
                <div class="app-info-cell">
                  <strong>{{ row.appName }}</strong>
                  <code class="app-code-pill">{{ row.appCode }}</code>
                </div>
              </td>
              <td>
                <span class="endpoint-name">{{ row.name || '未命名接口' }}</span>
              </td>
              <td>
                <div class="path-cell">
                  <span :class="['method-tag', `method-${row.method.toLowerCase()}`]">{{ row.method }}</span>
                  <code class="path-code">{{ row.path }}</code>
                </div>
              </td>
              <td>
                <div class="status-cell">
                  <span class="status-pill published">
                    <span class="dot-indicator"></span>
                    已发布
                  </span>
                  <span class="version-text">发布 {{ publishedVersionFor(row) }}</span>
                </div>
              </td>
              <td>
                <div class="status-cell">
                  <span :class="['status-pill', cacheState(row) === 'cached' ? 'cached' : 'uncached']">
                    <span class="dot-indicator"></span>
                    {{ cacheState(row) === 'cached' ? '已缓存' : '待刷新' }}
                  </span>
                  <span :class="['version-text', { 'version-mismatch': cacheVersionMismatch(row) }]">
                    缓存 {{ cachedVersionFor(row) }}
                  </span>
                </div>
              </td>
              <td>
                <span class="refresh-time-text">{{ formatRefreshTime(row.cacheRefreshedAt) }}</span>
              </td>
              <td style="text-align: right">
                <button
                  type="button"
                  class="row-refresh"
                  :disabled="!!busyAction"
                  @click="refreshRow(row)"
                >
                  <Loader2 v-if="busyAction === `row:${row.id}`" :size="12" class="spin" />
                  <RefreshCw v-else :size="12" />
                  <span>刷新</span>
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="!loading && filteredRows.length" class="cache-table-footer">
        <label class="select-all-label">
          <input
            type="checkbox"
            :checked="allVisibleSelected"
            @change="toggleAll(($event.target as HTMLInputElement).checked)"
          />
          <span>全选本页</span>
        </label>
        <span class="footer-tip">
          <Info :size="13" />
          <span>刷新仅更新接口 SQL 配置快照，不影响业务数据查询。</span>
        </span>
      </div>
      <UiPagination
        v-if="!loading && filteredRows.length"
        v-model:page="currentPage"
        v-model:pageSize="pageSize"
        :total="filteredRows.length"
      />
    </section>
  </div>
</template>

<style scoped>
.cache-management-page {
  width: 100%;
  max-width: 1400px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 16px;
  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "SF Pro Display", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
  -webkit-font-smoothing: antialiased;
  -moz-osx-font-smoothing: grayscale;
}

/* Breadcrumb */
.cache-crumb {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: #64748b;
  margin-bottom: -4px;
}
.cache-crumb span {
  color: #64748b;
}
.cache-crumb .crumb-sep {
  color: #cbd5e1;
}
.cache-crumb .crumb-current {
  color: #0f172a;
  font-weight: 600;
}

/* Hero */
.page-hero {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 20px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
}

.hero-left {
  display: flex;
  align-items: center;
}

.hero-title-row {
  display: flex;
  align-items: center;
  gap: 12px;
}

.hero-badge-icon {
  width: 40px;
  height: 40px;
  border-radius: 8px;
  background: #eff6ff;
  color: #0052d9;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.page-hero h1 {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
  color: #0f172a;
  line-height: 1.3;
}

.hero-sub {
  margin: 3px 0 0;
  font-size: 12.5px;
  color: #64748b;
  line-height: 1.4;
}

/* Stats Overview Bar */
.stats-overview-bar {
  display: flex;
  align-items: center;
  gap: 18px;
  padding: 12px 20px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03);
  flex-wrap: wrap;
}

.stat-item {
  display: flex;
  align-items: baseline;
  gap: 8px;
}

.stat-label {
  font-size: 12px;
  color: #64748b;
  font-weight: 500;
}

.stat-num {
  font-size: 16px;
  font-weight: 700;
  color: #0f172a;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.stat-num.color-green {
  color: #16a34a;
}
.stat-num.color-amber {
  color: #d97706;
}
.stat-num.color-blue {
  color: #0052d9;
}
.stat-num.color-slate {
  color: #475569;
  font-size: 13.5px;
  font-weight: 600;
}

.status-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  display: inline-block;
}
.status-dot.healthy {
  background: #16a34a;
  box-shadow: 0 0 0 2px #dcfce7;
}
.status-dot.unhealthy {
  background: #d97706;
  box-shadow: 0 0 0 2px #fef3c7;
}

.stat-divider {
  width: 1px;
  height: 18px;
  background: #e2e8f0;
}

.stat-badges-group {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 8px;
}

.stat-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  padding: 2px 8px;
  border-radius: 4px;
}

.stat-badge.verify {
  background: #f1f5f9;
  color: #475569;
  border: 1px solid #e2e8f0;
}

.stat-badge.refresh-time {
  background: #eff6ff;
  color: #1e40af;
  border: 1px solid #dbeafe;
}

/* Notice & Error */
.cache-notice {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  background: #f0fdf4;
  border: 1px solid #bbf7d0;
  border-radius: 8px;
  color: #15803d;
  font-size: 13px;
}

.cache-error {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  background: #fef2f2;
  border: 1px solid #fecaca;
  border-radius: 8px;
  color: #b91c1c;
  font-size: 13px;
}

.cache-error button {
  margin-left: auto;
}

/* Table Card & Toolbar */
.cache-table-card {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
  overflow: hidden;
}

.cache-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 16px;
  border-bottom: 1px solid #eef2f7;
  flex-wrap: wrap;
}

.toolbar-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.toolbar-select {
  height: 32px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background-color: #ffffff;
  color: #1e293b;
  font-size: 12.5px;
  padding: 0 28px 0 10px;
  outline: none;
}

.search-input-wrap {
  position: relative;
  display: flex;
  align-items: center;
  width: 280px;
}

.search-input-wrap input {
  width: 100%;
  height: 32px;
  padding: 0 12px 0 30px;
  font-size: 12.5px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
  color: #1e293b;
  outline: none;
  transition: border-color 0.15s;
}

.search-input-wrap input:focus {
  border-color: #0052d9;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
}

.search-ico {
  position: absolute;
  left: 9px;
  color: #94a3b8;
  pointer-events: none;
}

.toolbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

/* Table */
.table-scroll {
  overflow-x: auto;
  overflow-y: auto;
  max-height: calc(100vh - 360px);
  min-height: 280px;
  position: relative;
}

.cache-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}

.cache-table th {
  position: sticky;
  top: 0;
  z-index: 10;
  height: 40px;
  background: #f8fafc;
  color: #475569;
  font-size: 12.5px;
  font-weight: 600;
  text-align: left;
  padding: 0 16px;
  border-bottom: 1px solid #e2e8f0;
  box-shadow: 0 1px 0 #e2e8f0;
}

.cache-table td {
  padding: 12px 16px;
  border-bottom: 1px solid #f1f5f9;
  color: #334155;
  vertical-align: middle;
}

.cache-table tbody tr:hover {
  background-color: #f8fafc;
}

.app-info-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.app-info-cell strong {
  color: #0f172a;
  font-size: 13px;
}

.app-code-pill {
  font-size: 11px;
  color: #64748b;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.endpoint-name {
  color: #0f172a;
  font-weight: 500;
}

.path-cell {
  display: flex;
  align-items: center;
  gap: 6px;
}

.method-tag {
  font-size: 10px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 3px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}
.method-get {
  background: #dcfce7;
  color: #15803d;
}
.method-post {
  background: #dbeafe;
  color: #1d4ed8;
}
.method-put {
  background: #fef3c7;
  color: #b45309;
}
.method-delete {
  background: #fee2e2;
  color: #b91c1c;
}

.path-code {
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  color: #334155;
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  padding: 2px 8px;
  border-radius: 12px;
  font-weight: 500;
}

.status-pill .dot-indicator {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.status-pill.published {
  background: #ecfdf5;
  color: #047857;
}
.status-pill.published .dot-indicator {
  background: #10b981;
}

.status-pill.cached {
  background: #eff6ff;
  color: #1d4ed8;
}
.status-pill.cached .dot-indicator {
  background: #3b82f6;
}

.status-pill.uncached {
  background: #fffbeb;
  color: #b45309;
}
.status-pill.uncached .dot-indicator {
  background: #f59e0b;
}

.status-cell {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}

.version-text {
  font-size: 11px;
  color: #64748b;
  white-space: nowrap;
}

.version-mismatch {
  color: #b45309;
  font-weight: 600;
}

.refresh-time-text {
  font-size: 12px;
  color: #64748b;
}

.row-refresh {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px 10px;
  font-size: 12px;
  border: 1px solid #cbd5e1;
  background: #ffffff;
  color: #334155;
  border-radius: 4px;
  cursor: pointer;
  transition: all 0.15s ease;
}

.row-refresh:hover:not(:disabled) {
  border-color: #0052d9;
  color: #0052d9;
  background: #eff6ff;
}

.row-refresh:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.cache-table-footer {
  display: flex;
  align-items: center;
  padding: 10px 16px;
  border-top: 1px solid #f1f5f9;
  font-size: 12.5px;
  color: #64748b;
  gap: 16px;
  background: #fafbfc;
}

.select-all-label {
  display: flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  user-select: none;
  font-weight: 500;
  color: #334155;
}

.footer-tip {
  display: flex;
  align-items: center;
  gap: 4px;
  color: #64748b;
  font-size: 12px;
}

.cache-empty {
  padding: 48px 16px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  color: #64748b;
  font-size: 13px;
}

.empty-ico {
  color: #94a3b8;
  margin-bottom: 4px;
}

.spin {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 32px;
  padding: 0 14px;
  border-radius: 6px;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.15s ease;
  border: 1px solid transparent;
  outline: none;
}

.btn-primary {
  background-color: #0052d9;
  color: #ffffff;
}
.btn-primary:hover:not(:disabled) {
  background-color: #003cab;
}

.btn.line {
  background-color: #ffffff;
  border-color: #cbd5e1;
  color: #334155;
}
.btn.line:hover:not(:disabled) {
  border-color: #94a3b8;
  background-color: #f8fafc;
}

.btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.btn-sm {
  height: 30px;
  padding: 0 10px;
  font-size: 12px;
}
</style>
