<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  ScrollText, RefreshCw, ChevronLeft, ChevronRight,
  AlertCircle, AlertTriangle, Check, Copy, X, Loader2
} from 'lucide-vue-next'
import * as api from '../api/client'
import {
  formatAuditTime,
  copyText,
  type NormalizedEndpointCall,
} from '../open/call'
import {
  parseCallLogsQuery,
  serializeCallLogsQuery,
  createRequestSequenceGuard,
  computePagination,
  normalizePageBound,
  deriveAppOptions,
  deriveEndpointOptions,
  callLogPersistenceWarning,
  PAGE_SIZE,
  type CallLogOutcomeFilter,
} from '../callLogsState'
import UiSelect, { type SelectOption } from '../components/UiSelect.vue'
import type { App, EndpointSummary, CallLogPersistence } from '../types'

const route = useRoute()
const router = useRouter()

let isUnmounted = false
const sequenceGuard = createRequestSequenceGuard()
const metadataSequenceGuard = createRequestSequenceGuard()

const apps = ref<App[]>([])
const endpoints = ref<EndpointSummary[]>([])
const appsLoading = ref(false)
const endpointsLoading = ref(false)
const metadataNotice = ref('')

const initialQuery = parseCallLogsQuery(route.query as Record<string, unknown>)
const filterAppId = ref(initialQuery.appId)
const filterEndpointId = ref(initialQuery.endpointId)
const filterOutcome = ref<CallLogOutcomeFilter>(initialQuery.outcome)
const currentPage = ref(initialQuery.page)
const pageSize = PAGE_SIZE

const items = ref<NormalizedEndpointCall[]>([])
const total = ref(0)
const loading = ref(false)
const loadError = ref('')
const persistence = ref<CallLogPersistence | null>(null)
const persistenceWarning = computed(() => callLogPersistenceWarning(persistence.value))

const detailLog = ref<NormalizedEndpointCall | null>(null)
const copiedField = ref('')
let copyTimer: ReturnType<typeof setTimeout> | null = null

const appOptions = computed(() => deriveAppOptions(apps.value, filterAppId.value, items.value))
const endpointOptions = computed(() => deriveEndpointOptions(endpoints.value, filterEndpointId.value, items.value))

const uiAppOptions = computed<SelectOption[]>(() => [
  { label: '全部应用', value: '' },
  ...appOptions.value.map((a) => ({
    label: a.label,
    value: a.id,
  })),
])

const uiEndpointOptions = computed<SelectOption[]>(() => [
  { label: '全部接口', value: '' },
  ...endpointOptions.value.map((ep) => ({
    label: ep.label,
    value: ep.id,
  })),
])

const outcomeOptions: SelectOption[] = [
  { label: '全部结果', value: 'all' },
  { label: '成功', value: 'success' },
  { label: '失败', value: 'failed' },
  { label: '未知', value: 'unknown' },
]

const pagination = computed(() => {
  return computePagination({
    total: total.value,
    limit: pageSize,
    page: currentPage.value,
  })
})

const totalPages = computed(() => pagination.value.totalPages)

async function loadApps() {
  appsLoading.value = true
  metadataNotice.value = ''
  try {
    const list = await api.listApps()
    if (isUnmounted) return
    apps.value = Array.isArray(list) ? list : []
  } catch (err) {
    if (isUnmounted) return
    metadataNotice.value = '应用目录暂时无法加载，历史日志仍可查看'
  } finally {
    if (!isUnmounted) {
      appsLoading.value = false
    }
  }
}

async function loadEndpointsForApp(appId: string) {
  const seq = metadataSequenceGuard.next()
  endpoints.value = []
  if (!appId) {
    endpointsLoading.value = false
    return
  }
  endpointsLoading.value = true
  try {
    const list = await api.listEndpoints(appId)
    if (!metadataSequenceGuard.isLatest(seq) || isUnmounted || filterAppId.value !== appId) {
      return
    }
    endpoints.value = Array.isArray(list) ? list : []
  } catch (err) {
    if (!metadataSequenceGuard.isLatest(seq) || isUnmounted || filterAppId.value !== appId) {
      return
    }
    endpoints.value = []
    metadataNotice.value = '接口列表暂时无法加载，历史日志仍可查看'
  } finally {
    if (metadataSequenceGuard.isLatest(seq) && !isUnmounted) {
      endpointsLoading.value = false
    }
  }
}

/**
 * 同步 URL Query：
 * 筛选改变或翻页使用 router.push 保留浏览器历史；
 * 刷新或越界页码校正使用 router.replace 避免污染历史。
 */
function updateUrlQuery(opts?: { mode?: 'push' | 'replace'; pageReset?: boolean }) {
  const mode = opts?.mode ?? 'push'
  if (opts?.pageReset) {
    currentPage.value = 1
  }

  const query = serializeCallLogsQuery({
    appId: filterAppId.value,
    endpointId: filterEndpointId.value,
    outcome: filterOutcome.value,
    page: currentPage.value,
  })

  if (mode === 'replace') {
    router.replace({ path: route.path, query }).catch(() => {})
  } else {
    router.push({ path: route.path, query }).catch(() => {})
  }
}

async function fetchLogs(targetPage?: number) {
  const seq = sequenceGuard.next()
  const pageToFetch = typeof targetPage === 'number' ? targetPage : currentPage.value

  loading.value = true
  loadError.value = ''

  try {
    const res = await api.listCallLogs({
      appId: filterAppId.value || undefined,
      endpointId: filterEndpointId.value || undefined,
      outcome: filterOutcome.value,
      limit: pageSize,
      offset: Math.max(0, (pageToFetch - 1) * pageSize),
    })

    if (!sequenceGuard.isLatest(seq) || isUnmounted) {
      return
    }

    items.value = Array.isArray(res?.items) ? res.items : []
    total.value = typeof res?.total === 'number' ? res.total : 0
    persistence.value = res.persistence ?? null

    // 针对被删除记录导致的页码越界做幂等校正（静默 replace URL）
    const bound = normalizePageBound(pageToFetch, total.value, pageSize)
    if (bound.isOutOfRange && bound.validPage !== pageToFetch) {
      currentPage.value = bound.validPage
      updateUrlQuery({ mode: 'replace' })
      void fetchLogs(bound.validPage)
      return
    }
  } catch (err: unknown) {
    if (!sequenceGuard.isLatest(seq) || isUnmounted) {
      return
    }
    const message = err instanceof Error ? err.message : String(err)
    loadError.value = `获取调用日志失败: ${message}`
    items.value = []
    total.value = 0
  } finally {
    if (sequenceGuard.isLatest(seq) && !isUnmounted) {
      loading.value = false
    }
  }
}

function onAppChange(val?: unknown) {
  if (typeof val === 'string') {
    filterAppId.value = val
  }
  sequenceGuard.invalidate()
  metadataSequenceGuard.invalidate()
  endpoints.value = []
  filterEndpointId.value = ''
  currentPage.value = 1
  updateUrlQuery({ mode: 'push', pageReset: true })
  void loadEndpointsForApp(filterAppId.value)
  void fetchLogs(1)
}

function onEndpointChange(val?: unknown) {
  if (typeof val === 'string') {
    filterEndpointId.value = val
  }
  sequenceGuard.invalidate()
  currentPage.value = 1
  updateUrlQuery({ mode: 'push', pageReset: true })
  void fetchLogs(1)
}

function onOutcomeChange(val?: unknown) {
  if (typeof val === 'string') {
    filterOutcome.value = val as CallLogOutcomeFilter
  }
  sequenceGuard.invalidate()
  currentPage.value = 1
  updateUrlQuery({ mode: 'push', pageReset: true })
  void fetchLogs(1)
}

function onRefresh() {
  sequenceGuard.invalidate()
  currentPage.value = 1
  updateUrlQuery({ mode: 'replace', pageReset: true })
  void fetchLogs(1)
}

function onPrevPage() {
  if (pagination.value.hasPrev && !loading.value) {
    currentPage.value -= 1
    updateUrlQuery({ mode: 'push', pageReset: false })
    void fetchLogs(currentPage.value)
  }
}

function onNextPage() {
  if (pagination.value.hasNext && !loading.value) {
    currentPage.value += 1
    updateUrlQuery({ mode: 'push', pageReset: false })
    void fetchLogs(currentPage.value)
  }
}

const visiblePages = computed(() => {
  const current = currentPage.value
  const count = totalPages.value
  if (count <= 7) {
    return Array.from({ length: count }, (_, i) => i + 1)
  }
  const pages: (number | 'ellipsis-prev' | 'ellipsis-next')[] = [1]
  if (current > 3) {
    pages.push('ellipsis-prev')
  }
  const start = Math.max(2, current - 1)
  const end = Math.min(count - 1, current + 1)
  for (let i = start; i <= end; i++) {
    pages.push(i)
  }
  if (current < count - 2) {
    pages.push('ellipsis-next')
  }
  pages.push(count)
  return pages
})

function onGoToPage(targetPage: number) {
  if (targetPage === currentPage.value || loading.value) return
  if (targetPage >= 1 && targetPage <= totalPages.value) {
    currentPage.value = targetPage
    updateUrlQuery({ mode: 'push', pageReset: false })
    void fetchLogs(targetPage)
  }
}

const jumpPageInput = ref('')
function onJumpSubmit() {
  const num = parseInt(jumpPageInput.value.trim(), 10)
  if (!Number.isNaN(num) && num >= 1 && num <= totalPages.value) {
    onGoToPage(num)
  }
  jumpPageInput.value = ''
}

function openDetail(log: NormalizedEndpointCall) {
  detailLog.value = log
}

function closeDetail() {
  detailLog.value = null
}

async function doCopy(text: string, fieldName: string) {
  if (!text) return
  const ok = await copyText(text)
  if (ok) {
    copiedField.value = fieldName
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = setTimeout(() => {
      copiedField.value = ''
    }, 2000)
  }
}

function formatJson(val: unknown): string {
  if (val === undefined) return '无'
  try {
    return JSON.stringify(val, null, 2)
  } catch {
    return String(val)
  }
}

function onKeyDown(e: KeyboardEvent) {
  if (e.key === 'Escape' && detailLog.value) {
    closeDetail()
  }
}

onMounted(() => {
  window.addEventListener('keydown', onKeyDown)

  // 并行独立加载：日志查询不被慢 metadata 阻塞
  void loadApps()
  if (filterAppId.value) {
    void loadEndpointsForApp(filterAppId.value)
  }
  void fetchLogs(currentPage.value)
})

onBeforeUnmount(() => {
  isUnmounted = true
  window.removeEventListener('keydown', onKeyDown)
  if (copyTimer) clearTimeout(copyTimer)
  sequenceGuard.invalidate()
  metadataSequenceGuard.invalidate()
})

// 监听浏览器前进/后退（popstate）还原筛选、页码与列表
watch(
  () => route.query,
  (newQuery) => {
    const parsed = parseCallLogsQuery(newQuery as Record<string, unknown>)
    const appChanged = parsed.appId !== filterAppId.value
    const endpointChanged = parsed.endpointId !== filterEndpointId.value
    const outcomeChanged = parsed.outcome !== filterOutcome.value
    const pageChanged = parsed.page !== currentPage.value

    if (appChanged || endpointChanged || outcomeChanged || pageChanged) {
      sequenceGuard.invalidate()
      filterAppId.value = parsed.appId
      filterEndpointId.value = parsed.endpointId
      filterOutcome.value = parsed.outcome
      currentPage.value = parsed.page

      if (appChanged) {
        metadataSequenceGuard.invalidate()
        void loadEndpointsForApp(parsed.appId)
      }
      void fetchLogs(parsed.page)
    }
  },
)
</script>

<template>
  <div class="call-logs-page">
    <!-- Header Hero Banner -->
    <header class="page-hero-card">
      <div class="hero-main-info">
        <div class="hero-avatar-box">
          <ScrollText :size="22" />
        </div>
        <div>
          <div class="hero-title-row">
            <h1>调用日志</h1>
            <span class="hero-badge">审计中心</span>
          </div>
          <p class="hero-desc">记录所有已发布接口的正式请求日志，提供全局多维筛选、分页查看及参数脱敏报文详情。</p>
        </div>
      </div>
      <div class="hero-action-buttons">
        <button class="btn ghost btn-sm" :disabled="loading" @click="onRefresh" title="刷新并返回第 1 页">
          <RefreshCw :size="13" :class="{ spin: loading }" /> 刷新
        </button>
      </div>
    </header>

    <!-- Main Section Card -->
    <section class="logs-container-card">
      <!-- Toolbar Filters -->
      <div class="logs-toolbar">
        <div class="filter-group">
          <!-- App Filter -->
          <div class="filter-item">
            <label class="filter-label" for="select-app">应用</label>
            <UiSelect
              id="select-app"
              v-model="filterAppId"
              :options="uiAppOptions"
              align="left"
              size="md"
              class="filter-select-ui filter-app-select"
              @change="onAppChange"
            />
          </div>

          <!-- Endpoint Filter -->
          <div class="filter-item">
            <label class="filter-label" for="select-endpoint">接口</label>
            <UiSelect
              id="select-endpoint"
              v-model="filterEndpointId"
              :options="uiEndpointOptions"
              align="left"
              size="md"
              :disabled="(!filterAppId && !filterEndpointId) || endpointsLoading"
              class="filter-select-ui filter-endpoint-select"
              @change="onEndpointChange"
            />
          </div>

          <!-- Outcome Filter -->
          <div class="filter-item">
            <label class="filter-label" for="select-outcome">执行结果</label>
            <UiSelect
              id="select-outcome"
              v-model="filterOutcome"
              :options="outcomeOptions"
              align="left"
              size="md"
              class="filter-select-ui filter-outcome-select"
              @change="onOutcomeChange"
            />
          </div>
        </div>

        <div class="toolbar-meta">
          <span v-if="metadataNotice" class="metadata-notice-text" :title="metadataNotice">{{ metadataNotice }} · </span>
          <span class="total-text">共 {{ total }} 条记录</span>
        </div>
      </div>

      <div v-if="persistenceWarning" class="persistence-warning" role="alert">
        <AlertTriangle :size="16" />
        <span>{{ persistenceWarning }}</span>
      </div>

      <!-- Error State -->
      <div v-if="loadError" class="badbox error-box">
        <AlertCircle :size="16" />
        <span>{{ loadError }}</span>
        <button class="btn line btn-xs" @click="() => fetchLogs()">重试</button>
      </div>

      <!-- Loading State -->
      <div v-else-if="loading && !items.length" class="state-placeholder loading-placeholder">
        <Loader2 :size="24" class="spin" />
        <span>正在加载调用日志…</span>
      </div>

      <!-- Empty State -->
      <div v-else-if="!items.length" class="state-placeholder empty-placeholder">
        <ScrollText :size="32" class="text-muted" />
        <p class="empty-title">暂无调用记录</p>
        <p class="empty-desc text-muted">{{ persistenceWarning ? '日志保存尚未确认，暂时没有可显示的记录。' : '当前筛选条件下暂无调用记录' }}</p>
      </div>

      <!-- Logs Table -->
      <div v-else class="table-scroll">
        <table class="call-logs-table">
          <thead>
            <tr>
              <th style="width: 160px">调用时间</th>
              <th style="width: 140px">应用</th>
              <th style="width: 160px">接口名称</th>
              <th>请求方法 / 完整路径</th>
              <th style="width: 90px">发布版本</th>
              <th style="width: 90px">结果</th>
              <th style="width: 80px">状态码</th>
              <th style="width: 80px">耗时</th>
              <th style="width: 130px">客户端</th>
              <th style="width: 70px; text-align: center">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in items" :key="item.id">
              <td class="font-mono text-muted" :title="item.time">
                {{ formatAuditTime(item.time) }}
              </td>
              <td class="cell-ellipsis" :title="`${item.appName} (${item.appCode})`">
                {{ item.appName || item.appCode || '—' }}
              </td>
              <td class="cell-ellipsis font-medium" :title="item.endpointName">
                {{ item.endpointName || '—' }}
              </td>
              <td>
                <div class="path-row">
                  <span :class="['method-badge', item.method.toLowerCase()]">
                    {{ item.method }}
                  </span>
                  <code class="path-mono" :title="item.path">{{ item.path }}</code>
                </div>
              </td>
              <td>
                <span v-if="item.revisionLabel" class="rev-badge">{{ item.revisionLabel }}</span>
                <span v-else class="text-muted">—</span>
              </td>
              <td>
                <span
                  class="log-status-pill"
                  :class="{
                    success: item.outcome === 'success',
                    failed: item.outcome === 'failed',
                    unknown: item.outcome === 'unknown',
                  }"
                >
                  {{ item.result }}
                </span>
                <span v-if="item.durable === false" class="pending-log-badge" title="该日志尚未确认保存，执行结果以请求响应为准">待保存</span>
              </td>
              <td class="font-mono" :title="`HTTP ${item.httpStatus ?? '—'}`">
                {{ item.httpStatus ?? '—' }}
              </td>
              <td class="font-mono text-muted" :title="item.durationLabel">
                {{ item.durationLabel }}
              </td>
              <td class="font-mono text-muted cell-ellipsis" :title="item.clientAddress">
                {{ item.clientAddress || '—' }}
              </td>
              <td style="text-align: center">
                <button
                  type="button"
                  class="btn ghost btn-xs"
                  @click="openDetail(item)"
                  title="查看完整审计报文"
                >
                  详情
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- Pagination Footer -->
      <footer class="logs-pagination-bar">
        <div class="pagination-info">
          <span class="total-badge">共 <strong class="num">{{ total }}</strong> 条记录</span>
          <span class="page-size-chip">{{ pageSize }} 条 / 页</span>
          <span v-if="totalPages > 1" class="page-range">第 {{ currentPage }} / {{ totalPages }} 页</span>
        </div>
        <div class="pagination-controls">
          <button
            type="button"
            class="pagination-nav-btn prev"
            :disabled="!pagination.hasPrev || loading"
            @click="onPrevPage"
            title="上一页"
          >
            <ChevronLeft :size="13" /> <span>上一页</span>
          </button>

          <div class="page-numbers">
            <template v-for="(p, idx) in visiblePages" :key="idx">
              <span v-if="typeof p === 'string'" class="page-ellipsis">…</span>
              <button
                v-else
                type="button"
                class="page-num-btn"
                :class="{ active: p === currentPage }"
                :disabled="loading"
                @click="onGoToPage(p)"
              >
                {{ p }}
              </button>
            </template>
          </div>

          <button
            type="button"
            class="pagination-nav-btn next"
            :disabled="!pagination.hasNext || loading"
            @click="onNextPage"
            title="下一页"
          >
            <span>下一页</span> <ChevronRight :size="13" />
          </button>

          <div v-if="totalPages > 1" class="jump-box">
            <span>跳至</span>
            <input
              v-model="jumpPageInput"
              type="number"
              min="1"
              :max="totalPages"
              class="jump-input"
              @keydown.enter.prevent="onJumpSubmit"
              @blur="onJumpSubmit"
            />
            <span>页</span>
          </div>
        </div>
      </footer>
    </section>

    <!-- Detail Drawer / Modal -->
    <div v-if="detailLog" class="drawer-backdrop" @click="closeDetail">
      <aside class="detail-drawer" @click.stop>
        <header class="drawer-header">
          <div class="drawer-title-group">
            <ScrollText :size="18" class="text-blue" />
            <div>
              <h3>调用日志审计详情</h3>
              <span class="drawer-sub">请求追踪与执行快照</span>
            </div>
          </div>
          <button type="button" class="dialog-close-btn" @click="closeDetail" title="关闭详情 (Esc)">
            <X :size="16" />
          </button>
        </header>

        <div class="drawer-body">
          <!-- Error Alert Banner -->
          <div v-if="detailLog.failed" class="detail-error-card">
            <AlertTriangle :size="18" class="text-danger" />
            <div class="detail-error-content">
              <span class="detail-error-title">执行失败</span>
              <p class="detail-error-text">{{ detailLog.failureReason || '未提供具体错误信息' }}</p>
            </div>
          </div>

          <!-- Metadata KV Grid -->
          <section class="detail-section">
            <h4 class="section-title">请求基本信息</h4>
            <div class="kv-grid">
              <div class="kv-item col-2" v-if="detailLog.requestId">
                <span class="kv-label">请求 ID (requestId)</span>
                <span class="kv-value font-mono">
                  {{ detailLog.requestId }}
                  <button type="button" class="btn ghost btn-xs" @click="doCopy(detailLog.requestId, 'requestId')" title="复制请求 ID">
                    <Check v-if="copiedField === 'requestId'" :size="12" /><Copy v-else :size="12" />
                  </button>
                </span>
              </div>
              <div class="kv-item">
                <span class="kv-label">日志保存状态</span>
                <span class="kv-value">{{ detailLog.durable === true ? '已保存' : detailLog.durable === false ? '等待保存' : '未提供' }}</span>
              </div>
              <div class="kv-item">
                <span class="kv-label">调用时间</span>
                <span class="kv-value font-mono">{{ detailLog.time }}</span>
              </div>
              <div class="kv-item">
                <span class="kv-label">应用</span>
                <span class="kv-value">{{ detailLog.appName || '—' }} ({{ detailLog.appCode || '—' }})</span>
              </div>
              <div class="kv-item col-2">
                <span class="kv-label">接口名称与完整路径</span>
                <span class="kv-value">
                  <span class="font-medium">{{ detailLog.endpointName || '—' }}</span>
                  <span :class="['method-badge', detailLog.method.toLowerCase()]">{{ detailLog.method }}</span>
                  <code class="path-mono">{{ detailLog.path }}</code>
                </span>
              </div>
              <div class="kv-item">
                <span class="kv-label">生效版本</span>
                <span class="kv-value">
                  <span v-if="detailLog.revisionLabel" class="rev-badge">{{ detailLog.revisionLabel }}</span>
                  <span v-else class="text-muted">—</span>
                </span>
              </div>
              <div class="kv-item">
                <span class="kv-label">执行结果 / 业务码</span>
                <div class="kv-value">
                  <span
                    class="log-status-pill"
                    :class="{
                      success: detailLog.outcome === 'success',
                      failed: detailLog.outcome === 'failed',
                      unknown: detailLog.outcome === 'unknown',
                    }"
                  >
                    {{ detailLog.result }}
                  </span>
                  <span v-if="detailLog.code" class="result-code-chip">({{ detailLog.code }})</span>
                </div>
              </div>
              <div class="kv-item">
                <span class="kv-label">HTTP 状态码</span>
                <span class="kv-value font-mono">{{ detailLog.httpStatus ?? '—' }}</span>
              </div>
              <div class="kv-item">
                <span class="kv-label">执行耗时</span>
                <span class="kv-value font-mono">{{ detailLog.durationLabel }}</span>
              </div>
              <div class="kv-item">
                <span class="kv-label">影响行数</span>
                <span class="kv-value font-mono">{{ detailLog.rowOrAffectedCount ?? '—' }}</span>
              </div>
              <div class="kv-item">
                <span class="kv-label">客户端地址</span>
                <span class="kv-value font-mono">{{ detailLog.clientAddress || '—' }}</span>
              </div>
              <div class="kv-item col-2" v-if="detailLog.errorId">
                <span class="kv-label">追踪 ID (errorId)</span>
                <span class="kv-value font-mono">
                  {{ detailLog.errorId }}
                  <button
                    type="button"
                    class="btn-copy-icon"
                    title="复制追踪 ID"
                    @click="doCopy(detailLog.errorId, 'errorId')"
                  >
                    <Check v-if="copiedField === 'errorId'" :size="12" class="text-success" />
                    <Copy v-else :size="12" />
                  </button>
                </span>
              </div>
            </div>
          </section>

          <!-- Request Params Section (Desensitized) -->
          <section class="detail-section">
            <div class="section-header-inline">
              <h4 class="section-title">请求入参（已脱敏）</h4>
              <span class="safe-tag">敏感字段已掩码 ***</span>
            </div>
            <pre class="json-viewer-box"><code>{{ formatJson(detailLog.params) }}</code></pre>
          </section>

          <!-- Full Record JSON -->
          <section class="detail-section">
            <details class="full-json-details">
              <summary class="full-json-summary">查看完整日志对象 JSON</summary>
              <pre class="json-viewer-box raw-json"><code>{{ formatJson(detailLog) }}</code></pre>
            </details>
          </section>
        </div>

        <footer class="drawer-footer">
          <button type="button" class="btn ghost btn-sm" @click="closeDetail">关闭</button>
        </footer>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.persistence-warning {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin: 12px 16px;
  padding: 10px 12px;
  color: #854d0e;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 6px;
  font-size: 13px;
  line-height: 1.6;
}
.persistence-warning svg { flex-shrink: 0; margin-top: 2px; }
.pending-log-badge { display: block; margin-top: 4px; color: #854d0e; font-size: 11px; }
.call-logs-page {
  padding: 20px 24px;
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-height: 100%;
}

.page-hero-card {
  background: #fff;
  border: 1px solid var(--line, #e2e8f0);
  border-radius: 8px;
  padding: 16px 20px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  box-shadow: 0 1px 2px rgba(31, 42, 55, 0.04);
}

.hero-main-info {
  display: flex;
  align-items: center;
  gap: 14px;
}

.hero-avatar-box {
  width: 44px;
  height: 44px;
  border-radius: 8px;
  background: #eff6ff;
  color: #2563eb;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.hero-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.hero-title-row h1 {
  font-size: 18px;
  font-weight: 600;
  color: #0f172a;
  margin: 0;
}

.hero-badge {
  font-size: 11px;
  font-weight: 600;
  background: #f1f5f9;
  color: #475569;
  padding: 2px 6px;
  border-radius: 4px;
}

.hero-desc {
  margin: 4px 0 0;
  font-size: 13px;
  color: #64748b;
}

.logs-container-card {
  background: #fff;
  border: 1px solid var(--line, #e2e8f0);
  border-radius: 8px;
  box-shadow: 0 1px 2px rgba(31, 42, 55, 0.04);
  display: flex;
  flex-direction: column;
}

.logs-toolbar {
  padding: 14px 16px;
  border-bottom: 1px solid var(--line, #e2e8f0);
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}

.filter-group {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.filter-item {
  display: flex;
  align-items: center;
  gap: 6px;
}

.filter-label {
  font-size: 13px;
  font-weight: 500;
  color: #475569;
  white-space: nowrap;
}

.filter-select-ui {
  font-size: 13px;
}

.filter-app-select {
  min-width: 170px;
  max-width: 280px;
}

.filter-endpoint-select {
  min-width: 170px;
  max-width: 320px;
}

.filter-outcome-select {
  min-width: 120px;
  max-width: 160px;
}

.toolbar-meta {
  font-size: 13px;
  color: #64748b;
  display: flex;
  align-items: center;
  gap: 6px;
}

.metadata-notice-text {
  color: #d97706;
  font-size: 12px;
}

.table-scroll {
  overflow-x: auto;
  min-height: 240px;
}

.call-logs-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
  text-align: left;
}

.call-logs-table th {
  background: #f8fafc;
  color: #475569;
  font-weight: 600;
  padding: 9px 12px;
  border-bottom: 1px solid var(--line, #e2e8f0);
  white-space: nowrap;
}

.call-logs-table td {
  padding: 10px 12px;
  border-bottom: 1px solid #f1f5f9;
  color: #334155;
  vertical-align: middle;
}

.call-logs-table tr:hover td {
  background: #f8fafc;
}

.cell-ellipsis {
  max-width: 150px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.path-mono {
  font-family: ui-monospace, monospace;
  font-size: 12px;
  color: #0f172a;
  background: #f1f5f9;
  padding: 2px 6px;
  border-radius: 4px;
  margin-left: 6px;
  word-break: break-all;
}

.rev-badge {
  font-family: ui-monospace, monospace;
  font-size: 11px;
  background: #eff6ff;
  color: #1d4ed8;
  padding: 2px 6px;
  border-radius: 4px;
  font-weight: 600;
  white-space: nowrap;
}

.log-status-pill {
  display: inline-flex;
  align-items: center;
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 9999px;
  white-space: nowrap;
}

.log-status-pill.success,
.log-status-pill.pass {
  background: #dcfce7;
  color: #16a34a;
}

.log-status-pill.failed,
.log-status-pill.fail {
  background: #fee2e2;
  color: #dc2626;
}

.log-status-pill.unknown,
.log-status-pill.neutral {
  background: #f1f5f9;
  color: #475569;
}

.logs-pagination-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 20px;
  border-top: 1px solid #edf2f7;
  background: #ffffff;
  border-bottom-left-radius: 8px;
  border-bottom-right-radius: 8px;
  font-size: 13px;
  box-sizing: border-box;
}

.pagination-info {
  display: flex;
  align-items: center;
  gap: 12px;
  color: #64748b;
  font-size: 13px;
}

.total-badge {
  font-size: 13px;
  color: #475569;
}

.total-badge .num {
  font-weight: 600;
  color: #0f172a;
  margin: 0 2px;
}

.page-size-chip {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 4px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  font-size: 11.5px;
  color: #64748b;
  font-weight: 500;
}

.page-range {
  font-size: 12.5px;
  color: #94a3b8;
}

.pagination-controls {
  display: flex;
  align-items: center;
  gap: 6px;
}

.pagination-nav-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 32px;
  padding: 0 10px;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  background: #ffffff;
  color: #334155;
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.15s ease;
  user-select: none;
}

.pagination-nav-btn:hover:not(:disabled) {
  border-color: #0052d9;
  color: #0052d9;
  background: #f0f6ff;
}

.pagination-nav-btn:disabled {
  background: #f8fafc;
  border-color: #f1f5f9;
  color: #cbd5e1;
  cursor: not-allowed;
}

.page-numbers {
  display: flex;
  align-items: center;
  gap: 4px;
}

.page-num-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 32px;
  height: 32px;
  padding: 0 6px;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  background: #ffffff;
  color: #334155;
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.15s ease;
  user-select: none;
}

.page-num-btn:hover:not(.active):not(:disabled) {
  border-color: #0052d9;
  color: #0052d9;
  background: #f0f6ff;
}

.page-num-btn.active {
  background: #0052d9;
  border-color: #0052d9;
  color: #ffffff;
  font-weight: 600;
  box-shadow: 0 1px 3px rgba(0, 82, 217, 0.25);
}

.page-num-btn:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}

.page-ellipsis {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 24px;
  height: 32px;
  color: #94a3b8;
  font-size: 12px;
}

.jump-box {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-left: 6px;
  padding-left: 10px;
  border-left: 1px solid #e2e8f0;
  font-size: 12.5px;
  color: #64748b;
}

.jump-input {
  width: 44px;
  height: 30px;
  padding: 0 4px;
  text-align: center;
  border: 1px solid #cbd5e1;
  border-radius: 5px;
  font-size: 12.5px;
  color: #0f172a;
  background: #ffffff;
  appearance: textfield;
}

.jump-input::-webkit-inner-spin-button,
.jump-input::-webkit-outer-spin-button {
  -webkit-appearance: none;
  margin: 0;
}

.jump-input:focus {
  outline: none;
  border-color: #0052d9;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.12);
}

@media (max-width: 768px) {
  .logs-pagination-bar {
    flex-direction: column;
    gap: 12px;
    align-items: flex-start;
  }
  .pagination-controls {
    width: 100%;
    justify-content: space-between;
    flex-wrap: wrap;
  }
}

.state-placeholder {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 60px 20px;
  gap: 10px;
  color: #64748b;
}

.error-box {
  margin: 16px;
  display: flex;
  align-items: center;
  gap: 8px;
}

.empty-title {
  font-size: 15px;
  font-weight: 600;
  color: #334155;
  margin: 4px 0 0;
}

.empty-desc {
  font-size: 13px;
  margin: 0;
}

/* Detail Drawer */
.drawer-backdrop {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(2px);
  z-index: 1000;
  display: flex;
  justify-content: flex-end;
}

.detail-drawer {
  width: 580px;
  max-width: 90vw;
  height: 100%;
  background: #fff;
  display: flex;
  flex-direction: column;
  box-shadow: -4px 0 24px rgba(0, 0, 0, 0.15);
  animation: slideLeft 0.2s ease-out;
}

@keyframes slideLeft {
  from { transform: translateX(100%); }
  to { transform: translateX(0); }
}

.drawer-header {
  padding: 16px 20px;
  border-bottom: 1px solid #e2e8f0;
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.drawer-title-group {
  display: flex;
  align-items: center;
  gap: 10px;
}

.drawer-title-group h3 {
  font-size: 16px;
  font-weight: 600;
  color: #0f172a;
  margin: 0;
}

.drawer-sub {
  font-size: 12px;
  color: #64748b;
}

.drawer-body {
  flex: 1;
  overflow-y: auto;
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 20px;
}

.detail-error-card {
  background: #fef2f2;
  border: 1px solid #fecaca;
  border-radius: 6px;
  padding: 12px 14px;
  display: flex;
  gap: 10px;
}

.detail-error-content {
  flex: 1;
}

.detail-error-title {
  font-size: 12.5px;
  font-weight: 600;
  color: #991b1b;
}

.detail-error-text {
  margin: 4px 0 0;
  font-size: 12.5px;
  color: #b91c1c;
  word-break: break-all;
}

.detail-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.section-title {
  font-size: 13.5px;
  font-weight: 600;
  color: #1e293b;
  margin: 0;
}

.section-header-inline {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.safe-tag {
  font-size: 11px;
  background: #f0fdf4;
  color: #166534;
  border: 1px solid #bbf7d0;
  border-radius: 4px;
  padding: 1px 6px;
}

.kv-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px 14px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 12px 14px;
}

.kv-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.kv-item.col-2 {
  grid-column: span 2;
}

.kv-label {
  font-size: 11.5px;
  color: #64748b;
  font-weight: 500;
}

.kv-value {
  font-size: 12.5px;
  color: #0f172a;
  word-break: break-all;
  display: flex;
  align-items: center;
  gap: 4px;
}

.path-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}

.btn-copy-icon {
  background: transparent;
  border: 0;
  cursor: pointer;
  color: #64748b;
  padding: 2px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 3px;
}

.btn-copy-icon:hover {
  background: #e2e8f0;
  color: #0f172a;
}

.result-code-chip {
  font-size: 11px;
  color: #64748b;
  font-family: ui-monospace, monospace;
}

.json-viewer-box {
  background: #0f172a;
  color: #f8fafc;
  font-family: ui-monospace, monospace;
  font-size: 12px;
  line-height: 1.5;
  padding: 12px 14px;
  border-radius: 6px;
  overflow: auto;
  max-height: 240px;
  margin: 0;
}

.full-json-details summary {
  cursor: pointer;
  font-size: 12.5px;
  color: #2563eb;
  user-select: none;
}

.full-json-details summary:hover {
  text-decoration: underline;
}

.drawer-footer {
  padding: 14px 20px;
  border-top: 1px solid #e2e8f0;
  display: flex;
  justify-content: flex-end;
  background: #f8fafc;
}

.spin {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
</style>
