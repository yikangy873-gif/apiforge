<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  AlertCircle,
  CheckCircle2,
  DatabaseZap,
  Info,
  Loader2,
  RefreshCw,
  RotateCcw,
  Search,
  Server,
  X,
} from 'lucide-vue-next'
import * as api from '../api/client'
import type { App, EndpointSummary } from '../types'
import type { PublishedRouteCacheStatus } from '../api/client'
import UiSelect from '../components/UiSelect.vue'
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

const appOptions = computed(() => [
  { label: '全部应用', value: 'all' },
  ...apps.value.map((app) => ({
    label: app.name,
    value: app.id,
    badge: app.code,
  })),
])

const cacheStatusOptions = [
  { label: '全部状态', value: 'all' },
  { label: '已缓存', value: 'cached' },
  { label: '待刷新', value: 'uncached' },
]

const publishedRows = computed(() => rows.value.filter((row) => Boolean(row.published)))
const filteredRows = computed(() => {
  const query = search.value.trim().toLowerCase()
  return publishedRows.value.filter((row) => {
    if (appFilter.value !== 'all' && row.appId !== appFilter.value) return false
    if (
      query &&
      ![row.name, row.path, row.appName, row.appCode].some((value) =>
        value.toLowerCase().includes(query)
      )
    )
      return false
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

const selectedRows = computed(() => publishedRows.value.filter((row) => selectedIds.value.has(row.id)))
const allVisibleSelected = computed(
  () => pagedRows.value.length > 0 && pagedRows.value.every((row) => selectedIds.value.has(row.id))
)
const healthy = computed(() => status.value?.healthy === true)
const hitRate = computed(() => {
  const hits = Number(status.value?.hits || 0)
  const misses = Number(status.value?.misses || 0)
  const total = hits + misses
  return total > 0 ? `${((hits / total) * 100).toFixed(1)}%` : '暂无数据'
})
const latestRefresh = computed(() => {
  const timestamps = filteredRows.value
    .map((row) => row.cacheRefreshedAt)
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
  return (
    typeof row?.publishedRevisionNumber === 'number' &&
    typeof row?.cacheRevisionNumber === 'number' &&
    row.publishedRevisionNumber !== row.cacheRevisionNumber
  )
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
  return new Date(time).toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

function resetFilters() {
  search.value = ''
  appFilter.value = 'all'
  cacheFilter.value = 'all'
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
    const results = await Promise.all(
      appList.map(async (app) => {
        const endpoints = await api.listEndpoints(app.id)
        return endpoints.map((endpoint) => ({
          ...endpoint,
          appName: app.name,
          appCode: app.code,
        }))
      })
    )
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
  pagedRows.value.forEach((row) => (checked ? next.add(row.id) : next.delete(row.id)))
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
    if (!result.cacheReady)
      throw new Error(
        result.message ||
          `全量刷新失败，写入 ${result.written} 个，失败 ${result.failed} 个`
      )
    rowState.value = Object.fromEntries(
      publishedRows.value.map((row) => [row.id, 'cached'])
    )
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
  resetFilters,
})

onMounted(reload)
</script>

<template>
  <div class="cache-management-page">
    <!-- Breadcrumb -->
    <nav class="cache-crumb" aria-label="路径导航">
      <span class="crumb-parent">接口管理</span>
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
            <p class="hero-sub">
              按应用和接口筛选已发布接口，集中刷新配置快照缓存。业务数据仍由配置的数据源实时查询。
            </p>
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
      <!-- Toolbar -->
      <div class="cache-toolbar">
        <div class="toolbar-left">
          <UiSelect
            v-model="appFilter"
            :options="appOptions"
            size="sm"
            style="min-width: 140px"
            aria-label="按应用筛选"
          />

          <div class="search-input-wrap">
            <Search :size="14" class="search-ico" />
            <input
              v-model="search"
              type="text"
              class="search-input"
              placeholder="搜索接口名称、路径或应用..."
              aria-label="搜索接口名称或路径"
            />
            <button
              v-if="search"
              type="button"
              class="search-clear-btn"
              title="清空搜索"
              aria-label="清空搜索"
              @click="search = ''"
            >
              <X :size="12" />
            </button>
          </div>

          <UiSelect
            v-model="cacheFilter"
            :options="cacheStatusOptions"
            size="sm"
            style="min-width: 110px"
            aria-label="按缓存状态筛选"
          />

          <button
            v-if="search.trim() || appFilter !== 'all' || cacheFilter !== 'all'"
            type="button"
            class="btn-reset-filters"
            title="重置所有筛选条件"
            @click="resetFilters"
          >
            <RotateCcw :size="12" />
            <span>重置</span>
          </button>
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
            <span v-if="selectedRows.length" class="selected-badge">{{ selectedRows.length }}</span>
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

      <!-- Selection Context Banner (When items are checked) -->
      <div v-if="selectedRows.length" class="selection-banner">
        <div class="selection-banner-left">
          <span class="selection-dot"></span>
          <span>已勾选 <strong>{{ selectedRows.length }}</strong> 个已发布接口</span>
        </div>
        <div class="selection-banner-right">
          <button
            type="button"
            class="btn btn-primary btn-xs"
            :disabled="!!busyAction"
            @click="refreshSelected"
          >
            <Loader2 v-if="busyAction === 'selected'" :size="11" class="spin" />
            <RefreshCw v-else :size="11" />
            <span>立即批量刷新</span>
          </button>
          <button
            type="button"
            class="btn-clear-selection"
            @click="selectedIds = new Set()"
          >
            取消勾选
          </button>
        </div>
      </div>

      <!-- Loading / Empty / Content -->
      <div v-if="loading" class="cache-empty">
        <Loader2 :size="24" class="spin text-muted" />
        <p>正在加载已发布接口缓存数据…</p>
      </div>
      <div v-else-if="!filteredRows.length" class="cache-empty">
        <Server :size="32" class="empty-ico" />
        <strong>暂无符合条件的已发布接口</strong>
        <span>请调整筛选条件或清空搜索后重试。</span>
        <button
          v-if="search.trim() || appFilter !== 'all' || cacheFilter !== 'all'"
          type="button"
          class="btn ghost btn-sm"
          style="margin-top: 6px"
          @click="resetFilters"
        >
          <RotateCcw :size="12" />
          <span>重置筛选条件</span>
        </button>
      </div>
      <div v-else class="table-scroll">
        <table class="cache-table">
          <thead>
            <tr>
              <th class="col-check">
                <input
                  type="checkbox"
                  :checked="allVisibleSelected"
                  aria-label="全选当前列表"
                  @change="toggleAll(($event.target as HTMLInputElement).checked)"
                />
              </th>
              <th class="col-app">应用</th>
              <th class="col-name">接口名称</th>
              <th class="col-path">请求路径</th>
              <th class="col-pub-status">发布状态</th>
              <th class="col-cache-status">缓存状态</th>
              <th class="col-refresh-time">最近刷新</th>
              <th class="col-action">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in pagedRows"
              :key="row.id"
              :class="{ 'row-selected': selectedIds.has(row.id) }"
            >
              <td class="col-check">
                <input
                  type="checkbox"
                  :checked="selectedIds.has(row.id)"
                  :aria-label="`选择${row.name}`"
                  @change="toggleRow(row.id, ($event.target as HTMLInputElement).checked)"
                />
              </td>
              <td class="col-app">
                <div class="app-info-cell">
                  <strong>{{ row.appName }}</strong>
                  <code class="app-code-pill">{{ row.appCode }}</code>
                </div>
              </td>
              <td class="col-name">
                <span class="endpoint-name">{{ row.name || '未命名接口' }}</span>
              </td>
              <td class="col-path">
                <div class="path-cell">
                  <span :class="['method-tag', `method-${row.method.toLowerCase()}`]">{{
                    row.method
                  }}</span>
                  <code class="path-code">{{ row.path }}</code>
                </div>
              </td>
              <td class="col-pub-status">
                <div class="status-cell">
                  <span class="status-pill published">
                    <span class="dot-indicator"></span>
                    已发布
                  </span>
                  <span class="version-text">
                    发布 <code class="version-code">{{ publishedVersionFor(row) }}</code>
                  </span>
                </div>
              </td>
              <td class="col-cache-status">
                <div class="status-cell">
                  <span
                    :class="['status-pill', cacheState(row) === 'cached' ? 'cached' : 'uncached']"
                  >
                    <span class="dot-indicator"></span>
                    {{ cacheState(row) === 'cached' ? '已缓存' : '待刷新' }}
                  </span>
                  <span
                    :class="[
                      'version-text',
                      { 'version-mismatch': cacheVersionMismatch(row) },
                    ]"
                  >
                    缓存 <code class="version-code" :class="{ mismatch: cacheVersionMismatch(row) }">{{ cachedVersionFor(row) }}</code>
                  </span>
                </div>
              </td>
              <td class="col-refresh-time">
                <span
                  class="refresh-time-text"
                  :title="row.cacheRefreshedAt ? new Date(row.cacheRefreshedAt).toLocaleString('zh-CN') : ''"
                >
                  {{ formatRefreshTime(row.cacheRefreshedAt) }}
                </span>
              </td>
              <td class="col-action">
                <button
                  type="button"
                  class="row-refresh"
                  :disabled="!!busyAction"
                  title="刷新此接口缓存快照"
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

      <!-- Table Footer Selection/Tip -->
      <div v-if="!loading && filteredRows.length" class="cache-table-footer">
        <div class="footer-left">
          <label class="select-all-label">
            <input
              type="checkbox"
              :checked="allVisibleSelected"
              @change="toggleAll(($event.target as HTMLInputElement).checked)"
            />
            <span>全选本页</span>
          </label>
          <span v-if="selectedRows.length" class="selected-count-tag">
            已勾选 {{ selectedRows.length }} 项
          </span>
        </div>
        <div class="footer-right">
          <span class="footer-tip">
            <Info :size="13" />
            <span>刷新仅更新接口 SQL 配置快照，不影响业务数据实时查询。</span>
          </span>
        </div>
      </div>

      <!-- Pagination -->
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
  margin: 0;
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
  margin-bottom: 2px;
  font-size: 13px;
  color: #64748b;
}
.cache-crumb .crumb-parent {
  color: #64748b;
}
.cache-crumb .crumb-sep {
  color: #cbd5e1;
}
.cache-crumb .crumb-current {
  color: #0f172a;
  font-weight: 600;
}

/* Page Hero */
.page-hero {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  padding: 18px 24px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  flex-wrap: wrap;
}

.hero-left {
  display: flex;
  align-items: center;
}

.hero-title-row {
  display: flex;
  align-items: center;
  gap: 14px;
}

.hero-badge-icon {
  width: 44px;
  height: 44px;
  border-radius: 10px;
  background: #eff6ff;
  color: #0052d9;
  border: 1px solid #dbeafe;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.page-hero h1 {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
  color: #0f172a;
  line-height: 1.3;
}

.hero-sub {
  margin: 4px 0 0;
  font-size: 13px;
  color: #64748b;
  line-height: 1.5;
}

/* Stats Overview Bar */
.stats-overview-bar {
  display: flex;
  align-items: center;
  gap: 20px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 12px 20px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
  flex-wrap: wrap;
}

.stat-item {
  display: flex;
  align-items: center;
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
  color: #334155;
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
  height: 20px;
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
  border-radius: 12px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  overflow: hidden;
}

.cache-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 18px;
  border-bottom: 1px solid #eef2f7;
  background: #ffffff;
  flex-wrap: wrap;
}

.toolbar-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.search-input-wrap {
  position: relative;
  display: flex;
  align-items: center;
  width: 280px;
}

.search-input-wrap .search-ico {
  position: absolute;
  left: 11px;
  color: #94a3b8;
  pointer-events: none;
  z-index: 2;
}

.search-input-wrap input.search-input {
  width: 100%;
  height: 32px;
  padding: 0 30px 0 34px !important;
  font-size: 12.5px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
  color: #1e293b;
  outline: none;
  transition: all 0.15s ease;
}

.search-input-wrap input.search-input:hover {
  border-color: #94a3b8;
}

.search-input-wrap input.search-input:focus {
  border-color: #0052d9;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
  width: 320px;
}

.search-clear-btn {
  position: absolute;
  right: 7px;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  border: none;
  background: #f1f5f9;
  color: #64748b;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  padding: 0;
  transition: all 0.15s ease;
  z-index: 2;
}

.search-clear-btn:hover {
  background: #e2e8f0;
  color: #0f172a;
}

.btn-reset-filters {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 30px;
  padding: 0 8px;
  border: none;
  background: transparent;
  color: #64748b;
  font-size: 12px;
  cursor: pointer;
  border-radius: 4px;
  transition: all 0.15s ease;
}

.btn-reset-filters:hover {
  background: #f1f5f9;
  color: #0f172a;
}

.toolbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.selected-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  font-size: 11px;
  font-weight: 600;
  background: #0052d9;
  color: #ffffff;
  border-radius: 9px;
  margin-left: 2px;
}

/* Selection Context Banner */
.selection-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 18px;
  background: #eff6ff;
  border-bottom: 1px solid #dbeafe;
  font-size: 12.5px;
  color: #1e40af;
  animation: fadeIn 0.15s ease;
}

.selection-banner-left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.selection-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #0052d9;
}

.selection-banner-right {
  display: flex;
  align-items: center;
  gap: 10px;
}

.btn-clear-selection {
  border: none;
  background: transparent;
  color: #64748b;
  font-size: 12px;
  cursor: pointer;
  text-decoration: underline;
}

.btn-clear-selection:hover {
  color: #0f172a;
}

/* Table Area */
.table-scroll {
  overflow-x: auto;
  overflow-y: auto;
  max-height: calc(100vh - 360px);
  min-height: 280px;
  position: relative;
}

/* Cache Table Layout & Single-Line Proportional Columns */
.cache-table {
  width: 100%;
  min-width: 900px;
  border-collapse: collapse;
  font-size: 13px;
}

.cache-table th {
  position: sticky;
  top: 0;
  z-index: 10;
  height: 38px;
  background: #f8fafc;
  color: #64748b;
  font-size: 12px;
  font-weight: 600;
  text-align: left;
  padding: 9px 12px;
  border-bottom: 1px solid #e2e8f0;
  box-shadow: 0 1px 0 #e2e8f0;
  white-space: nowrap;
}

.cache-table td {
  padding: 9px 12px;
  border-bottom: 1px solid #f1f5f9;
  color: #1e293b;
  vertical-align: middle;
}

.cache-table tbody tr {
  transition: background-color 0.15s ease;
}

.cache-table tbody tr:hover {
  background-color: #f8fbff;
}

.cache-table tbody tr.row-selected {
  background-color: #f0f7ff;
}

/* Balanced Column Width Distributions (Single Line) */
.col-check {
  width: 44px;
  min-width: 44px;
  text-align: center;
  padding-left: 12px !important;
  padding-right: 6px !important;
}

.col-app {
  width: 17%;
  min-width: 150px;
}

.col-name {
  width: 18%;
  min-width: 150px;
}

.col-path {
  width: 23%;
  min-width: 170px;
}

.col-pub-status {
  width: 14%;
  min-width: 125px;
}

.col-cache-status {
  width: 14%;
  min-width: 125px;
}

.col-refresh-time {
  width: 14%;
  min-width: 110px;
}

.col-action {
  width: 88px;
  min-width: 88px;
  text-align: right;
  padding-right: 16px !important;
  white-space: nowrap;
}

.app-info-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}

.app-info-cell strong {
  color: #0f172a;
  font-size: 13px;
  font-weight: 600;
}

.app-code-pill {
  display: inline-block;
  font-size: 11px;
  color: #64748b;
  font-family: ui-monospace, "SF Mono", Menlo, Monaco, Consolas, monospace;
  background: #f1f5f9;
  padding: 1px 6px;
  border-radius: 4px;
  line-height: 1.4;
}

.endpoint-name {
  color: #0f172a;
  font-weight: 600;
  font-size: 13px;
}

.path-cell {
  display: flex;
  align-items: center;
  gap: 7px;
  white-space: nowrap;
}

.method-tag {
  font-size: 9.5px;
  font-weight: 700;
  padding: 1.5px 5px;
  border-radius: 4px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  text-transform: uppercase;
  flex-shrink: 0;
}
.method-get {
  background: #e0f2fe;
  color: #0369a1;
}
.method-post {
  background: #eff6ff;
  color: #0052d9;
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
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 11.5px;
  color: #334155;
  background: #f1f5f9;
  padding: 1.5px 6px;
  border-radius: 4px;
}

.status-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  padding: 2px 7px;
  border-radius: 12px;
  font-weight: 500;
  width: fit-content;
}

.status-pill .dot-indicator {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}

.status-pill.published {
  background: #dcfce7;
  color: #15803d;
}

.status-pill.cached {
  background: #eff6ff;
  color: #1d4ed8;
}

.status-pill.uncached {
  background: #fffbeb;
  color: #b45309;
}

.version-text {
  font-size: 11px;
  color: #64748b;
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

.version-code {
  font-family: ui-monospace, "SF Mono", Menlo, Monaco, Consolas, monospace;
  font-size: 10.5px;
  background: #f1f5f9;
  color: #475569;
  padding: 1px 5px;
  border-radius: 4px;
  font-weight: 500;
}

.version-code.mismatch {
  background: #fef3c7;
  color: #b45309;
  font-weight: 600;
}

.version-text.version-mismatch {
  color: #d97706;
  font-weight: 600;
}

.refresh-time-text {
  font-size: 12px;
  color: #64748b;
  white-space: nowrap;
}

.row-refresh {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  padding: 4px 10px;
  font-size: 12px;
  font-weight: 500;
  border: 1px solid #cbd5e1;
  background: #ffffff;
  color: #334155;
  border-radius: 5px;
  cursor: pointer;
  white-space: nowrap;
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

/* Footer & Sub-bar */
.cache-table-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 16px;
  border-top: 1px solid #f1f5f9;
  font-size: 12.5px;
  color: #64748b;
  background: #fafbfc;
}

.footer-left {
  display: flex;
  align-items: center;
  gap: 12px;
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

.selected-count-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  border-radius: 10px;
  background: #eff6ff;
  color: #0052d9;
  font-size: 11.5px;
  font-weight: 600;
}

.footer-tip {
  display: flex;
  align-items: center;
  gap: 5px;
  color: #94a3b8;
  font-size: 12px;
}

.cache-empty {
  padding: 56px 16px;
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
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}

@keyframes fadeIn {
  from {
    opacity: 0;
    transform: translateY(-4px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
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

.btn-xs {
  height: 24px;
  padding: 0 8px;
  font-size: 11.5px;
}

/* Media Queries matching AppApisView resolution adaptation */
@media (min-width: 1600px) {
  .page-hero {
    padding: 20px 28px;
  }
  .page-hero h1 {
    font-size: 21px;
  }
  .hero-sub {
    font-size: 13.5px;
  }
  .stats-overview-bar {
    padding: 14px 24px;
    gap: 24px;
  }
  .stat-num {
    font-size: 17px;
  }
  .cache-toolbar {
    padding: 14px 20px;
  }
  .search-input-wrap {
    width: 320px;
  }
  .search-input-wrap input.search-input:focus {
    width: 360px;
  }
  .cache-table th {
    padding: 14px 18px;
    font-size: 12.5px;
  }
  .cache-table td {
    padding: 16px 18px;
    font-size: 14px;
  }
  .col-action {
    width: 104px;
    min-width: 104px;
    padding-right: 20px !important;
  }
  .endpoint-name {
    font-size: 14px;
  }
}

@media (max-width: 1024px) {
  .stats-overview-bar {
    gap: 14px;
  }
  .stat-badges-group {
    margin-left: 0;
    width: 100%;
    justify-content: flex-start;
    padding-top: 6px;
    border-top: 1px solid #f1f5f9;
  }
  .cache-toolbar {
    gap: 10px;
  }
  .search-input-wrap {
    width: 240px;
  }
}

@media (max-width: 768px) {
  .page-hero {
    flex-direction: column;
    align-items: flex-start;
    gap: 14px;
    padding: 14px 16px;
  }
  .stats-overview-bar {
    flex-direction: column;
    align-items: flex-start;
    gap: 10px;
  }
  .stat-divider {
    display: none;
  }
  .cache-toolbar {
    flex-direction: column;
    align-items: flex-start;
  }
  .toolbar-left,
  .toolbar-right {
    width: 100%;
  }
  .search-input-wrap {
    width: 100%;
  }
}
</style>
