<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  ScrollText, RefreshCw, ChevronLeft, ChevronRight,
  AlertCircle, AlertTriangle, Check, Copy, X, Loader2,
  Search, RotateCcw, BarChart3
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
  COUNT_CAP,
  type CallLogOutcomeFilter,
} from '../callLogsState'
import UiSelect, { type SelectOption } from '../components/UiSelect.vue'
import type { App, EndpointSummary, CallLogPersistence, CallLogsRange, CallLogStats } from '../types'

const route = useRoute()
const router = useRouter()

let isUnmounted = false
const sequenceGuard = createRequestSequenceGuard()
const metadataSequenceGuard = createRequestSequenceGuard()

const apps = ref<App[]>([])
const endpoints = ref<EndpointSummary[]>([])
const allEndpoints = ref<EndpointSummary[]>([])
const appsLoading = ref(false)
const endpointsLoading = ref(false)
const metadataNotice = ref('')
const activeTimePreset = ref<'15m' | '1h' | 'today' | '7d' | ''>('')

const initialQuery = parseCallLogsQuery(route.query as Record<string, unknown>)
const filterAppId = ref(initialQuery.appId)
const filterEndpointId = ref(initialQuery.endpointId)
const filterOutcome = ref<CallLogOutcomeFilter>(initialQuery.outcome)
const filterAppKeyword = ref(initialQuery.appKeyword ?? '')
const filterEndpointKeyword = ref(initialQuery.endpointKeyword ?? '')
const filterPayloadKeyword = ref(initialQuery.payloadKeyword ?? '')
const filterRequestKeyword = ref(initialQuery.requestKeyword ?? '')
const filterResponseKeyword = ref(initialQuery.responseKeyword ?? '')
const filterStartTime = ref(initialQuery.startTime ?? '')
const filterEndTime = ref(initialQuery.endTime ?? '')
const filterHttpStatus = ref(initialQuery.httpStatus ?? '')
const filterChannel = ref(initialQuery.channel ?? '')
const filterLookup = ref(initialQuery.lookup ?? '')
const currentPage = ref(initialQuery.page)
const initialPageSize = initialQuery.pageSize && [10, 20, 50].includes(initialQuery.pageSize)
  ? initialQuery.pageSize
  : (Number(route.query.pageSize) && [10, 20, 50].includes(Number(route.query.pageSize)) ? Number(route.query.pageSize) : PAGE_SIZE)
const pageSize = ref(initialPageSize)

const items = ref<NormalizedEndpointCall[]>([])
const total = ref(0)
const loading = ref(false)
const loadError = ref('')
const persistence = ref<CallLogPersistence | null>(null)
const persistenceWarning = computed(() => callLogPersistenceWarning(persistence.value))
/** 日志库模式：总数超过 1 万时只显示“1 万+”，页码跳转限前 1 万条，之后用游标往后翻 */
const totalCapped = ref(false)
const nextBefore = ref<string | null>(null)
const queryRange = ref<CallLogsRange | null>(null)
/** 超出页码范围后各页使用的游标：cursorTrail[i] 对应第 offsetPageLimit + i + 1 页 */
const cursorTrail = ref<string[]>([])
const offsetPageLimit = computed(() => Math.max(1, Math.floor(COUNT_CAP / pageSize.value)))
const inCursorMode = computed(() => currentPage.value > offsetPageLimit.value)

/** 调用统计（日志库模式）：拒绝计数与大报文接口，按当前调用时间筛选 */
const statsOpen = ref(false)
const stats = ref<CallLogStats | null>(null)
const statsLoading = ref(false)
const statsError = ref('')
let statsSeq = 0
const statsAvailable = computed(() => persistence.value?.store === 'postgres')

const REJECTION_LABELS: Record<string, string> = {
  NOT_FOUND: '接口不存在或未发布',
  METHOD_NOT_ALLOWED: '请求方法不对',
  PROTOCOL_MISMATCH: '入口协议不符',
  PUBLISHED_BUSY: '调用并发已满',
  SOURCE_BUSY: '数据源繁忙',
  CALL_LOG_BUSY: '日志缓冲已满',
  LOG_DROPPED: '日志未保存',
  ENDPOINT_MISCONFIGURED: '发布配置有误',
  IDEMPOTENCY_CONFLICT: '幂等键内容冲突',
  IDEMPOTENCY_UNKNOWN: '幂等请求执行中或结果未知',
  IDEMPOTENCY_CAPACITY: '幂等记录已满',
  IDEMPOTENCY_UNAVAILABLE: '幂等记录不可用',
}

function rejectionLabel(code: string): string {
  return REJECTION_LABELS[code] || code
}

function endpointLabel(id: string | null | undefined): string {
  if (!id) return '—'
  const ep = allEndpoints.value.find((e) => e.id === id) || endpoints.value.find((e) => e.id === id)
  return ep ? `${ep.name}（${ep.method} ${ep.path}）` : id
}

const rejectionReasons = computed(() =>
  Object.entries(stats.value?.rejections.byReason ?? {}).sort((a, b) => b[1] - a[1]),
)

async function loadStats() {
  const seq = ++statsSeq
  statsLoading.value = true
  statsError.value = ''
  try {
    const result = await api.getCallLogStats({
      startTime: filterStartTime.value.trim() || undefined,
      endTime: filterEndTime.value.trim() || undefined,
    })
    if (seq !== statsSeq || isUnmounted) return
    stats.value = result
  } catch (err: unknown) {
    if (seq !== statsSeq || isUnmounted) return
    stats.value = null
    statsError.value = `调用统计加载失败：${err instanceof Error ? err.message : String(err)}`
  } finally {
    if (seq === statsSeq && !isUnmounted) statsLoading.value = false
  }
}

function toggleStats() {
  statsOpen.value = !statsOpen.value
  if (statsOpen.value) void loadStats()
}

const detailLog = ref<NormalizedEndpointCall | null>(null)
const detailLoading = ref(false)
const detailError = ref('')
const fullPayloadLoading = ref(false)
let detailSeq = 0
const copiedField = ref('')
let copyTimer: ReturnType<typeof setTimeout> | null = null

const requestViewMode = ref<'code' | 'structure'>('code')
const responseViewMode = ref<'code' | 'structure'>('code')

const effectiveEndpoints = computed<EndpointSummary[]>(() => {
  if (filterAppId.value) {
    return endpoints.value
  }
  const merged = new Map<string, EndpointSummary>()
  for (const ep of allEndpoints.value) {
    if (ep?.id) merged.set(ep.id, ep)
  }
  for (const log of items.value) {
    if (log.endpointId && !merged.has(log.endpointId)) {
      merged.set(log.endpointId, {
        id: log.endpointId,
        appId: log.appId || '',
        name: log.endpointName || log.endpointId,
        path: log.path || '',
        method: (log.method as EndpointSummary['method']) || 'POST',
        datasourceId: null,
        datasourceName: '',
        testStatus: 'passed',
      })
    }
  }
  return Array.from(merged.values())
})

const appOptions = computed(() => deriveAppOptions(apps.value, filterAppId.value, items.value))
const endpointOptions = computed(() => deriveEndpointOptions(effectiveEndpoints.value, filterEndpointId.value, items.value))

const uiAppOptions = computed<SelectOption[]>(() => [
  { label: '全部应用', value: '' },
  ...appOptions.value.map((a) => {
    const name = a.name || a.label
    const showCode = Boolean(a.code && a.code !== name)
    let desc: string | undefined
    if (a.isHistorical) {
      desc = showCode ? `${a.code} · 当前筛选` : '当前筛选'
    } else if (showCode) {
      desc = a.code
    }
    return {
      label: name,
      value: a.id,
      desc,
    }
  }),
])

const uiEndpointOptions = computed<SelectOption[]>(() => [
  { label: '全部接口', value: '' },
  ...endpointOptions.value.map((ep) => ({
    label: ep.name || ep.label,
    value: ep.id,
    badge: ep.method || undefined,
    desc: ep.isHistorical ? (ep.path ? `${ep.path} · 当前筛选` : '当前筛选') : (ep.path || undefined),
  })),
])

const channelOptions: SelectOption[] = [
  { label: '全部入口', value: '' },
  { label: '公网 HTTPS', value: 'public_https' },
  { label: '公网 HTTP', value: 'public_http' },
  { label: '本机 / 内网', value: 'local' },
]

const CHANNEL_LABELS: Record<string, string> = {
  public_https: '公网 HTTPS',
  public_http: '公网 HTTP',
  local: '本机 / 内网',
}

function channelLabel(value: string): string {
  return CHANNEL_LABELS[value] || value || '—'
}

const TRANSACTION_LABELS: Record<string, string> = {
  committed: '已提交',
  rolled_back: '已回滚',
  unknown: '结果未知',
  none: '无事务',
}

function transactionLabel(value: string): string {
  return TRANSACTION_LABELS[value] || value || '—'
}

const MODE_LABELS: Record<string, string> = { sql: 'SQL', groovy: 'Groovy 脚本', workflow: '流程编排' }

function formatBytesLabel(bytes: number | null): string {
  if (bytes === null) return '—'
  if (bytes >= 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${bytes} B`
}

/** 经受信代理转发时直连地址与真实客户端 IP 不同，才单独显示转发方。 */
function forwardedPeer(log: NormalizedEndpointCall): boolean {
  return Boolean(log.peerAddress) && log.peerAddress !== (log.clientIp || log.clientAddress)
}

const totalLabel = computed(() => (totalCapped.value ? '1 万+' : String(total.value)))

/** 后端返回的实际查询时间范围（日志库模式）；未选时间时说明默认范围。 */
const rangeHint = computed(() => {
  const range = queryRange.value
  if (!range) return ''
  const text = `${formatAuditTime(range.start) || range.start} 至 ${formatAuditTime(range.end) || range.end}`
  if (!range.defaulted) return ''
  if (filterLookup.value.trim()) return `按 requestId / errorId 查询，范围为整个保留期（${text}）`
  if (filterRequestKeyword.value.trim() || filterResponseKeyword.value.trim() || filterPayloadKeyword.value.trim()) {
    return `按报文内容检索，未选时间时${filterEndpointId.value ? '查最近 24 小时' : '查最近 1 小时（选择接口后可放宽到 24 小时）'}：${text}`
  }
  return `未选时间，显示最近 24 小时：${text}`
})

const outcomeOptions: SelectOption[] = [
  { label: '全部结果', value: 'all' },
  { label: '成功', value: 'success' },
  { label: '失败', value: 'failed' },
  { label: '未知', value: 'unknown' },
]

const hasActiveFilters = computed(() =>
  Boolean(
    filterAppId.value ||
    filterEndpointId.value ||
    filterOutcome.value !== 'all' ||
    filterAppKeyword.value.trim() ||
    filterEndpointKeyword.value.trim() ||
    filterPayloadKeyword.value.trim() ||
    filterRequestKeyword.value.trim() ||
    filterResponseKeyword.value.trim() ||
    filterStartTime.value.trim() ||
    filterEndTime.value.trim() ||
    filterHttpStatus.value.trim() ||
    filterChannel.value ||
    filterLookup.value.trim()
  )
)

const pagination = computed(() => {
  return computePagination({
    total: total.value,
    limit: pageSize.value,
    page: currentPage.value,
  })
})

const totalPages = computed(() => pagination.value.totalPages)
/** 页码按钮只覆盖前 1 万条 */
const jumpablePages = computed(() => (totalCapped.value ? Math.min(totalPages.value, offsetPageLimit.value) : totalPages.value))
const canGoPrev = computed(() => currentPage.value > 1)
const canGoNext = computed(() => {
  if (totalCapped.value && currentPage.value >= offsetPageLimit.value) return Boolean(nextBefore.value)
  return pagination.value.hasNext
})

async function loadApps() {
  appsLoading.value = true
  metadataNotice.value = ''
  try {
    const list = await api.listApps()
    if (isUnmounted) return
    const appList = Array.isArray(list) ? list : []
    apps.value = appList

    const appsWithEndpoints = appList.filter((a) => (a.endpointCount ?? 0) > 0)
    if (appsWithEndpoints.length > 0) {
      const settled = await Promise.allSettled(
        appsWithEndpoints.map((a) => api.listEndpoints(a.id))
      )
      if (!isUnmounted) {
        const collected: EndpointSummary[] = []
        for (const res of settled) {
          if (res.status === 'fulfilled' && Array.isArray(res.value)) {
            collected.push(...res.value)
          }
        }
        allEndpoints.value = collected
      }
    }
  } catch {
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
  } catch {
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
    cursorTrail.value = []
  }

  const query = serializeCallLogsQuery({
    appId: filterAppId.value,
    endpointId: filterEndpointId.value,
    outcome: filterOutcome.value,
    appKeyword: filterAppKeyword.value,
    endpointKeyword: filterEndpointKeyword.value,
    payloadKeyword: filterPayloadKeyword.value,
    requestKeyword: filterRequestKeyword.value,
    responseKeyword: filterResponseKeyword.value,
    startTime: filterStartTime.value,
    endTime: filterEndTime.value,
    httpStatus: filterHttpStatus.value,
    channel: filterChannel.value,
    lookup: filterLookup.value,
    // 游标页不能从链接恢复，链接里只记录可直接跳转的页码。
    page: Math.min(currentPage.value, offsetPageLimit.value),
    pageSize: pageSize.value,
  })

  if (mode === 'replace') {
    router.replace({ path: route.path, query }).catch(() => {})
  } else {
    router.push({ path: route.path, query }).catch(() => {})
  }
}

async function fetchLogs(targetPage?: number) {
  const seq = sequenceGuard.next()
  let pageToFetch = typeof targetPage === 'number' ? targetPage : currentPage.value
  let before: string | undefined
  if (pageToFetch > offsetPageLimit.value) {
    before = cursorTrail.value[pageToFetch - offsetPageLimit.value - 1]
    if (!before) {
      // 没有游标（例如从链接打开）：回到可直接跳转的最后一页。
      pageToFetch = offsetPageLimit.value
      currentPage.value = pageToFetch
    }
  }

  loading.value = true
  loadError.value = ''

  try {
    const res = await api.listCallLogs({
      appId: filterAppId.value || undefined,
      endpointId: filterEndpointId.value || undefined,
      outcome: filterOutcome.value,
      appKeyword: filterAppKeyword.value.trim() || undefined,
      endpointKeyword: filterEndpointKeyword.value.trim() || undefined,
      payloadKeyword: filterPayloadKeyword.value.trim() || undefined,
      requestKeyword: filterRequestKeyword.value.trim() || undefined,
      responseKeyword: filterResponseKeyword.value.trim() || undefined,
      startTime: filterStartTime.value.trim() || undefined,
      endTime: filterEndTime.value.trim() || undefined,
      httpStatus: filterHttpStatus.value.trim() || undefined,
      channel: filterChannel.value || undefined,
      lookup: filterLookup.value.trim() || undefined,
      before,
      limit: pageSize.value,
      offset: before ? 0 : Math.max(0, (pageToFetch - 1) * pageSize.value),
    })

    if (!sequenceGuard.isLatest(seq) || isUnmounted) {
      return
    }

    items.value = Array.isArray(res?.items) ? res.items : []
    total.value = typeof res?.total === 'number' ? res.total : 0
    persistence.value = res.persistence ?? null
    totalCapped.value = res.totalCapped === true
    nextBefore.value = res.nextBefore ?? null
    queryRange.value = res.range ?? null
    if (before) return

    // 针对被删除记录导致的页码越界做幂等校正（静默 replace URL）
    const bound = normalizePageBound(pageToFetch, total.value, pageSize.value)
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
    totalCapped.value = false
    nextBefore.value = null
    queryRange.value = null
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
  filterAppKeyword.value = ''
  sequenceGuard.invalidate()
  metadataSequenceGuard.invalidate()
  endpoints.value = []
  filterEndpointId.value = ''
  currentPage.value = 1
  updateUrlQuery({ mode: 'push', pageReset: true })
  void loadEndpointsForApp(filterAppId.value)
  void fetchLogs(1)
}

function onAppKeywordUpdate(val: string) {
  filterAppKeyword.value = val
  if (val && filterAppId.value) {
    filterAppId.value = ''
    metadataSequenceGuard.invalidate()
    endpoints.value = []
  }
}

function onAppKeywordConfirm(val: string) {
  filterAppKeyword.value = val
  if (filterAppId.value) {
    filterAppId.value = ''
    metadataSequenceGuard.invalidate()
    endpoints.value = []
  }
  onSearch()
}

function onEndpointChange(val?: unknown) {
  if (typeof val === 'string') {
    filterEndpointId.value = val
  }
  filterEndpointKeyword.value = ''
  sequenceGuard.invalidate()
  currentPage.value = 1
  updateUrlQuery({ mode: 'push', pageReset: true })
  void fetchLogs(1)
}

function onEndpointKeywordUpdate(val: string) {
  filterEndpointKeyword.value = val
  if (val && filterEndpointId.value) {
    filterEndpointId.value = ''
  }
}

function onEndpointKeywordConfirm(val: string) {
  filterEndpointKeyword.value = val
  if (filterEndpointId.value) {
    filterEndpointId.value = ''
  }
  onSearch()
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

function onSearch() {
  if (statsOpen.value) void loadStats()
  sequenceGuard.invalidate()
  currentPage.value = 1
  updateUrlQuery({ mode: 'push', pageReset: true })
  void fetchLogs(1)
}

function onResetFilters() {
  const hadApp = Boolean(filterAppId.value)
  filterAppId.value = ''
  filterEndpointId.value = ''
  filterOutcome.value = 'all'
  filterAppKeyword.value = ''
  filterEndpointKeyword.value = ''
  filterPayloadKeyword.value = ''
  filterRequestKeyword.value = ''
  filterResponseKeyword.value = ''
  filterStartTime.value = ''
  filterEndTime.value = ''
  filterHttpStatus.value = ''
  filterChannel.value = ''
  filterLookup.value = ''
  activeTimePreset.value = ''
  if (hadApp) {
    metadataSequenceGuard.invalidate()
    endpoints.value = []
  }
  sequenceGuard.invalidate()
  currentPage.value = 1
  updateUrlQuery({ mode: 'push', pageReset: true })
  void fetchLogs(1)
}

function onChannelChange(val?: unknown) {
  if (typeof val === 'string') {
    filterChannel.value = val
  }
  onSearch()
}

function clearKeywordField(field: 'app' | 'endpoint' | 'payload' | 'request' | 'response' | 'lookup' | 'status') {
  if (field === 'lookup') filterLookup.value = ''
  if (field === 'status') filterHttpStatus.value = ''
  if (field === 'app') filterAppKeyword.value = ''
  if (field === 'endpoint') filterEndpointKeyword.value = ''
  if (field === 'payload') filterPayloadKeyword.value = ''
  if (field === 'request') filterRequestKeyword.value = ''
  if (field === 'response') filterResponseKeyword.value = ''
  onSearch()
}

function onTimeInputChange() {
  activeTimePreset.value = ''
  onSearch()
}

function formatLocalDateTimeInput(d: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`
}

function applyTimePreset(preset: '15m' | '1h' | 'today' | '7d' | 'clear') {
  if (preset === 'clear') {
    activeTimePreset.value = ''
    filterStartTime.value = ''
    filterEndTime.value = ''
    onSearch()
    return
  }
  const now = new Date()
  const end = formatLocalDateTimeInput(now)
  let start = ''
  if (preset === '15m') {
    start = formatLocalDateTimeInput(new Date(now.getTime() - 15 * 60 * 1000))
  } else if (preset === '1h') {
    start = formatLocalDateTimeInput(new Date(now.getTime() - 60 * 60 * 1000))
  } else if (preset === 'today') {
    const startOfDay = new Date(now.getFullYear(), now.getMonth(), now.getDate(), 0, 0, 0)
    start = formatLocalDateTimeInput(startOfDay)
  } else if (preset === '7d') {
    start = formatLocalDateTimeInput(new Date(now.getTime() - 7 * 24 * 60 * 60 * 1000))
  }
  activeTimePreset.value = preset
  filterStartTime.value = start
  filterEndTime.value = end
  onSearch()
}

function onRefresh() {
  sequenceGuard.invalidate()
  currentPage.value = 1
  updateUrlQuery({ mode: 'replace', pageReset: true })
  void fetchLogs(1)
}

function onPrevPage() {
  if (canGoPrev.value && !loading.value) {
    currentPage.value -= 1
    updateUrlQuery({ mode: inCursorMode.value ? 'replace' : 'push', pageReset: false })
    void fetchLogs(currentPage.value)
  }
}

function onNextPage() {
  if (!canGoNext.value || loading.value) return
  if (totalCapped.value && currentPage.value >= offsetPageLimit.value) {
    // 超过 1 万条：用本页最后一条作为游标往后翻。
    const index = currentPage.value - offsetPageLimit.value
    cursorTrail.value = [...cursorTrail.value.slice(0, index), nextBefore.value as string]
    currentPage.value += 1
    updateUrlQuery({ mode: 'replace', pageReset: false })
    void fetchLogs(currentPage.value)
    return
  }
  currentPage.value += 1
  updateUrlQuery({ mode: 'push', pageReset: false })
  void fetchLogs(currentPage.value)
}

function onPageSizeChange(e?: Event) {
  if (e) {
    const target = e.target as HTMLSelectElement
    const val = Number(target.value)
    if ([10, 20, 50].includes(val)) {
      pageSize.value = val
    }
  }
  currentPage.value = 1
  updateUrlQuery({ mode: 'push', pageReset: true })
  void fetchLogs(1)
}

const visiblePages = computed(() => {
  const current = Math.min(currentPage.value, jumpablePages.value)
  const count = jumpablePages.value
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
  if (targetPage >= 1 && targetPage <= jumpablePages.value) {
    currentPage.value = targetPage
    updateUrlQuery({ mode: 'push', pageReset: false })
    void fetchLogs(targetPage)
  }
}

const jumpPageInput = ref('')
function onJumpSubmit() {
  const num = parseInt(jumpPageInput.value.trim(), 10)
  if (!Number.isNaN(num) && num >= 1 && num <= jumpablePages.value) {
    onGoToPage(num)
  }
  jumpPageInput.value = ''
}

/** 日志库模式的列表只有摘要：打开详情时再读脱敏后的报文（超过 64 KB 先给前 64 KB）。 */
async function openDetail(log: NormalizedEndpointCall) {
  const seq = ++detailSeq
  detailLog.value = log
  detailError.value = ''
  requestViewMode.value = 'code'
  responseViewMode.value = 'code'
  if (!log.payloadDeferred) return
  detailLoading.value = true
  try {
    const loaded = await api.getCallLog(log.id, log.at)
    if (seq !== detailSeq || isUnmounted) return
    detailLog.value = loaded
  } catch (err: unknown) {
    if (seq !== detailSeq || isUnmounted) return
    detailError.value = `报文加载失败：${err instanceof Error ? err.message : String(err)}`
  } finally {
    if (seq === detailSeq && !isUnmounted) detailLoading.value = false
  }
}

async function loadFullDetail(): Promise<NormalizedEndpointCall | null> {
  const current = detailLog.value
  if (!current) return null
  if (!current.requestTruncated && !current.responseTruncated) return current
  const seq = detailSeq
  fullPayloadLoading.value = true
  try {
    const loaded = await api.getCallLog(current.id, current.at, true)
    if (seq !== detailSeq || isUnmounted) return null
    detailLog.value = loaded
    return loaded
  } catch (err: unknown) {
    if (seq === detailSeq && !isUnmounted) detailError.value = `完整报文加载失败：${err instanceof Error ? err.message : String(err)}`
    return null
  } finally {
    if (seq === detailSeq && !isUnmounted) fullPayloadLoading.value = false
  }
}

/** 下载完整报文（JSON 文件），大报文先读取完整内容。 */
async function downloadPayload(kind: 'request' | 'response') {
  const log = await loadFullDetail()
  if (!log) return
  const value = kind === 'request' ? log.params : log.responseBody
  const text = kind === 'request' ? formatJson(value) : formatResponseBodyText(value)
  const blob = new Blob([text], { type: 'application/json;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `${log.requestId || log.id}-${kind}.json`
  document.body.appendChild(link)
  link.click()
  link.remove()
  setTimeout(() => URL.revokeObjectURL(url), 0)
}

function closeDetail() {
  detailSeq++
  detailLog.value = null
  detailLoading.value = false
  detailError.value = ''
  fullPayloadLoading.value = false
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

function resolvedResponseBody(log: NormalizedEndpointCall | null): unknown {
  if (!log || log.responseBody === undefined) return undefined
  return log.responseBody
}

function formatResponseBodyText(val: unknown): string {
  if (val === undefined) return '该调用未采集返回报文'
  try {
    return JSON.stringify(val, null, 2)
  } catch {
    return String(val)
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

// 高性能 JSON 语法高亮分词器（不依赖外部包，避免 SSR/Vitest mock 异常）
const JSON_TOKEN_REGEX = /("(?:\\[\s\S]|[^"\\])*"(?:\s*:)?|\b(?:true|false|null)\b|-?\b\d+(?:\.\d+)?(?:[eE][+-]?\d+)?\b|[{}\[\],:])/g

function highlightJsonToLines(raw: string): { text: string; kind: string }[][] {
  if (!raw) return []
  try {
    return raw.split('\n').map((line) => {
      const tokens: { text: string; kind: string }[] = []
      let offset = 0
      for (const match of line.matchAll(JSON_TOKEN_REGEX)) {
        const idx = match.index ?? 0
        if (idx > offset) {
          tokens.push({ text: line.slice(offset, idx), kind: '' })
        }
        const rawText = match[0]
        if (rawText.endsWith(':') && rawText.startsWith('"')) {
          const colonIdx = rawText.lastIndexOf(':')
          tokens.push({ text: rawText.slice(0, colonIdx), kind: 'property' })
          tokens.push({ text: rawText.slice(colonIdx), kind: 'punctuation' })
        } else if (rawText.startsWith('"')) {
          tokens.push({ text: rawText, kind: 'string' })
        } else if (/^(?:true|false|null)$/.test(rawText)) {
          tokens.push({ text: rawText, kind: 'literal' })
        } else if (/^-?\d/.test(rawText)) {
          tokens.push({ text: rawText, kind: 'number' })
        } else if (/^[{}\[\],:]/.test(rawText)) {
          tokens.push({ text: rawText, kind: 'punctuation' })
        } else {
          tokens.push({ text: rawText, kind: '' })
        }
        offset = idx + rawText.length
      }
      if (offset < line.length) {
        tokens.push({ text: line.slice(offset), kind: '' })
      }
      return tokens
    })
  } catch {
    return raw.split('\n').map((line) => [{ text: line, kind: '' }])
  }
}

interface StructuredEntry {
  key: string
  type: string
  value: string
  raw: unknown
}

interface StructuredData {
  type: 'empty' | 'scalar' | 'object' | 'table' | 'list'
  columns?: string[]
  rows?: Record<string, unknown>[]
  entries?: StructuredEntry[]
  items?: unknown[]
  value?: unknown
}

function isPlainObject(val: unknown): val is Record<string, unknown> {
  return val !== null && typeof val === 'object' && !Array.isArray(val)
}

function isStructuredAvailable(val: unknown): boolean {
  if (val === null || val === undefined) return false
  if (typeof val === 'object') {
    if (Array.isArray(val)) {
      return (
        val.length > 0 &&
        val.every(isPlainObject) &&
        val.some((item) => Object.keys(item).length > 0)
      )
    }
    return Object.keys(val).length > 0
  }
  return false
}

function formatTableCell(row: unknown, col: string): string {
  if (!row || typeof row !== 'object') return '—'
  const val = (row as Record<string, unknown>)[col]
  if (val === undefined) return '—'
  if (val === null) return 'null'
  if (typeof val === 'object') {
    try {
      return JSON.stringify(val)
    } catch {
      return String(val)
    }
  }
  return String(val)
}

function extractStructuredData(val: unknown): StructuredData {
  if (val === null || val === undefined) return { type: 'empty', value: val }
  if (typeof val !== 'object') return { type: 'scalar', value: val }
  if (Array.isArray(val)) {
    if (val.length === 0) return { type: 'empty', value: val }
    if (val.every(isPlainObject)) {
      const colSet = new Set<string>()
      for (const item of val) {
        for (const k of Object.keys(item)) colSet.add(k)
      }
      return { type: 'table', columns: Array.from(colSet), rows: val }
    }
    return { type: 'list', items: val }
  }
  const entries: StructuredEntry[] = Object.entries(val as Record<string, unknown>).map(([key, v]) => {
    const vType = v === null ? 'null' : Array.isArray(v) ? 'array' : typeof v
    let displayVal = ''
    if (v === null) displayVal = 'null'
    else if (typeof v === 'object') {
      try { displayVal = JSON.stringify(v) } catch { displayVal = String(v) }
    } else {
      displayVal = String(v)
    }
    return { key, type: vType, value: displayVal, raw: v }
  })
  return { type: 'object', entries }
}

const requestFormattedJson = computed(() => formatJson(detailLog.value?.params))
const requestHighlightedLines = computed(() => highlightJsonToLines(requestFormattedJson.value))
const requestStructured = computed(() => extractStructuredData(detailLog.value?.params))

const responseFormattedText = computed(() => {
  const resolved = resolvedResponseBody(detailLog.value)
  return formatResponseBodyText(resolved)
})
const responseHighlightedLines = computed(() => highlightJsonToLines(responseFormattedText.value))
const responseStructured = computed(() => {
  const resolved = resolvedResponseBody(detailLog.value)
  return extractStructuredData(resolved)
})

const fullJsonFormatted = computed(() => formatJson(detailLog.value))
const fullJsonHighlightedLines = computed(() => highlightJsonToLines(fullJsonFormatted.value))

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
})
</script>

<template>
  <div class="call-logs-page">
    <!-- Top Header -->
    <header class="page-top-bar">
      <div class="title-group">
        <div class="icon-wrap">
          <ScrollText :size="20" class="page-icon" />
        </div>
        <div>
          <div class="title-row">
            <h1 class="page-title">日志管理</h1>
            <span class="hub-badge">审计中心</span>
          </div>
          <p class="page-desc">
            记录所有已发布接口的正式请求日志，支持调用时间范围、应用、接口、报文模糊检索及脱敏快照详情查看。
          </p>
        </div>
      </div>
      <div class="top-actions">
        <button
          v-if="statsAvailable"
          type="button"
          class="btn ghost btn-sm"
          :class="{ active: statsOpen }"
          title="拒绝计数与大报文接口（按当前调用时间）"
          @click="toggleStats"
        >
          <BarChart3 :size="14" />
          <span>调用统计</span>
        </button>
        <button
          type="button"
          class="btn ghost btn-sm"
          :disabled="loading"
          @click="onRefresh"
          title="刷新日志列表"
        >
          <RefreshCw :size="14" :class="{ 'spin-animate': loading }" />
          <span>刷新</span>
        </button>
      </div>
    </header>

    <!-- Persistence Warning Banner -->
    <div
      v-if="persistenceWarning"
      class="persistence-warning"
      role="status"
      aria-live="polite"
    >
      <AlertTriangle :size="16" class="warn-icon" />
      <span class="warn-text">{{ persistenceWarning }}</span>
    </div>

    <!-- Metadata Non-blocking Notice Banner -->
    <div
      v-if="metadataNotice"
      class="metadata-notice"
      role="note"
    >
      <AlertCircle :size="14" class="notice-icon" />
      <span class="notice-text">{{ metadataNotice }}</span>
    </div>

    <!-- Filter Toolbar -->
    <section class="filter-toolbar">
      <div class="filter-row">
        <div class="filter-group">
          <label class="filter-label">应用</label>
          <div class="select-wrapper col-app">
            <UiSelect
              class="filter-select"
              align="left"
              searchable
              :model-value="filterAppId"
              :keyword="filterAppKeyword"
              :options="uiAppOptions"
              placeholder="全部应用"
              search-placeholder="全部应用 / 输入匹配"
              aria-label="应用筛选与模糊匹配"
              @change="onAppChange"
              @update:keyword="onAppKeywordUpdate"
              @keyword-confirm="onAppKeywordConfirm"
            />
          </div>
        </div>

        <div class="filter-group">
          <label class="filter-label">接口</label>
          <div class="select-wrapper col-endpoint">
            <UiSelect
              class="filter-select"
              align="left"
              searchable
              :model-value="filterEndpointId"
              :keyword="filterEndpointKeyword"
              :options="uiEndpointOptions"
              placeholder="全部接口"
              search-placeholder="全部接口 / 输入匹配"
              aria-label="接口筛选与模糊匹配"
              @change="onEndpointChange"
              @update:keyword="onEndpointKeywordUpdate"
              @keyword-confirm="onEndpointKeywordConfirm"
            />
          </div>
        </div>

        <div class="filter-group">
          <label class="filter-label">执行结果</label>
          <div class="select-wrapper narrow">
            <UiSelect
              class="filter-select"
              align="left"
              :model-value="filterOutcome"
              :options="outcomeOptions"
              placeholder="全部结果"
              @update:model-value="onOutcomeChange"
            />
          </div>
        </div>

        <div class="filter-group payload-filter-group">
          <label class="filter-label">入参报文</label>
          <div class="input-with-clear payload-input-wrap">
            <input
              v-model="filterRequestKeyword"
              type="text"
              class="filter-input payload-keyword-input"
              placeholder="请求入参模糊匹配"
              aria-label="入参报文模糊匹配"
              @keydown.enter.prevent="onSearch"
            />
            <button
              v-if="filterRequestKeyword"
              type="button"
              class="input-clear-btn"
              title="清空入参报文匹配"
              @click="clearKeywordField('request')"
            >
              <X :size="12" />
            </button>
          </div>
        </div>

        <div class="filter-group payload-filter-group">
          <label class="filter-label">出参报文</label>
          <div class="input-with-clear payload-input-wrap">
            <input
              v-model="filterResponseKeyword"
              type="text"
              class="filter-input payload-keyword-input"
              placeholder="返回报文 / 错误信息 / 业务码"
              aria-label="出参报文模糊匹配"
              @keydown.enter.prevent="onSearch"
            />
            <button
              v-if="filterResponseKeyword"
              type="button"
              class="input-clear-btn"
              title="清空出参报文匹配"
              @click="clearKeywordField('response')"
            >
              <X :size="12" />
            </button>
          </div>
        </div>
      </div>

      <div class="filter-row secondary-row">
        <div class="filter-group time-range-group">
          <label class="filter-label">调用时间</label>
          <div class="time-inputs-wrap">
            <input
              v-model="filterStartTime"
              type="datetime-local"
              class="filter-input time-input"
              aria-label="调用开始时间"
              placeholder="开始时间"
              @change="onTimeInputChange"
            />
            <span class="time-sep">至</span>
            <input
              v-model="filterEndTime"
              type="datetime-local"
              class="filter-input time-input"
              aria-label="调用结束时间"
              placeholder="结束时间"
              @change="onTimeInputChange"
            />
          </div>
          <div class="time-presets">
            <button
              type="button"
              class="preset-chip"
              :class="{ active: activeTimePreset === '15m' }"
              @click="applyTimePreset('15m')"
            >
              近15分
            </button>
            <button
              type="button"
              class="preset-chip"
              :class="{ active: activeTimePreset === '1h' }"
              @click="applyTimePreset('1h')"
            >
              近1小时
            </button>
            <button
              type="button"
              class="preset-chip"
              :class="{ active: activeTimePreset === 'today' }"
              @click="applyTimePreset('today')"
            >
              今日
            </button>
            <button
              type="button"
              class="preset-chip"
              :class="{ active: activeTimePreset === '7d' }"
              @click="applyTimePreset('7d')"
            >
              近7天
            </button>
            <button
              v-if="filterStartTime || filterEndTime"
              type="button"
              class="preset-chip clear-chip"
              title="清空时间范围"
              @click="applyTimePreset('clear')"
            >
              清空
            </button>
          </div>
        </div>

        <div class="filter-group">
          <label class="filter-label">状态码</label>
          <div class="input-with-clear status-input-wrap">
            <input
              v-model="filterHttpStatus"
              type="text"
              inputmode="numeric"
              maxlength="3"
              class="filter-input status-input"
              placeholder="如 500"
              aria-label="HTTP 状态码"
              @keydown.enter.prevent="onSearch"
            />
            <button
              v-if="filterHttpStatus"
              type="button"
              class="input-clear-btn"
              title="清空状态码"
              @click="clearKeywordField('status')"
            >
              <X :size="12" />
            </button>
          </div>
        </div>

        <div class="filter-group">
          <label class="filter-label">来源入口</label>
          <div class="select-wrapper narrow-plus">
            <UiSelect
              class="filter-select"
              align="left"
              :model-value="filterChannel"
              :options="channelOptions"
              placeholder="全部入口"
              aria-label="来源入口"
              @update:model-value="onChannelChange"
            />
          </div>
        </div>

        <div class="filter-group lookup-filter-group">
          <label class="filter-label">请求定位</label>
          <div class="input-with-clear payload-input-wrap">
            <input
              v-model="filterLookup"
              type="text"
              class="filter-input"
              placeholder="requestId / errorId，查整个保留期"
              aria-label="按 requestId 或 errorId 定位"
              @keydown.enter.prevent="onSearch"
            />
            <button
              v-if="filterLookup"
              type="button"
              class="input-clear-btn"
              title="清空请求定位"
              @click="clearKeywordField('lookup')"
            >
              <X :size="12" />
            </button>
          </div>
        </div>

        <div class="filter-actions">
          <button
            type="button"
            class="btn primary btn-sm filter-btn"
            :disabled="loading"
            @click="onSearch"
          >
            <Search :size="14" />
            <span>查询</span>
          </button>
          <button
            type="button"
            class="btn ghost btn-sm filter-btn"
            :disabled="loading || !hasActiveFilters"
            @click="onResetFilters"
          >
            <RotateCcw :size="14" />
            <span>重置</span>
          </button>
        </div>
      </div>
      <p v-if="rangeHint" class="range-hint">{{ rangeHint }}</p>
    </section>

    <!-- Call Stats Panel (database store only) -->
    <section v-if="statsOpen" class="stats-card" aria-label="调用统计">
      <header class="stats-header">
        <div>
          <h3 class="stats-title">调用统计</h3>
          <p v-if="stats" class="stats-range">
            {{ formatAuditTime(stats.range.start) || stats.range.start }} 至 {{ formatAuditTime(stats.range.end) || stats.range.end }}
            <template v-if="stats.range.defaulted">（未选时间，最近 24 小时）</template>
          </p>
        </div>
        <button type="button" class="btn ghost btn-xs" :disabled="statsLoading" @click="loadStats">
          <RefreshCw :size="12" :class="{ 'spin-animate': statsLoading }" /><span>刷新统计</span>
        </button>
      </header>
      <div v-if="statsError" class="stats-error">{{ statsError }}</div>
      <div v-else-if="statsLoading && !stats" class="stats-empty"><Loader2 :size="14" class="spin-animate" /> 正在统计…</div>
      <template v-else-if="stats">
        <div class="stats-block">
          <h4 class="stats-subtitle">
            拒绝计数 <span class="stats-total">共 {{ stats.rejections.total }} 次</span>
          </h4>
          <p class="stats-note">接口不存在、方法不对、协议不符、繁忙等拒绝不逐条记日志，只按分钟累计次数。</p>
          <div v-if="rejectionReasons.length" class="reason-chips">
            <span v-for="[code, count] in rejectionReasons" :key="code" class="reason-chip" :title="code">
              {{ rejectionLabel(code) }} <strong>{{ count }}</strong>
            </span>
          </div>
          <table v-if="stats.rejections.rows.length" class="stats-table">
            <thead>
              <tr><th>原因</th><th>来源入口</th><th>接口</th><th class="num-col">次数</th></tr>
            </thead>
            <tbody>
              <tr v-for="(row, idx) in stats.rejections.rows.slice(0, 20)" :key="idx">
                <td>{{ rejectionLabel(row.reason) }} <code class="code-tag">{{ row.reason }}</code></td>
                <td>{{ row.channel ? channelLabel(row.channel) : '—' }}</td>
                <td class="cell-ellipsis">{{ endpointLabel(row.endpointId) }}</td>
                <td class="num-col font-mono">{{ row.count }}</td>
              </tr>
            </tbody>
          </table>
          <p v-else class="stats-empty">这段时间没有拒绝。</p>
        </div>
        <div class="stats-block">
          <h4 class="stats-subtitle">大报文接口 <span class="stats-total">请求或响应超过 {{ formatBytesLabel(stats.largePayloadThresholdBytes) }}</span></h4>
          <table v-if="stats.largePayloads.length" class="stats-table">
            <thead>
              <tr>
                <th>接口</th><th class="num-col">大报文调用</th><th class="num-col">大请求 / 大响应</th>
                <th class="num-col">最大请求</th><th class="num-col">最大响应</th><th class="num-col">平均响应</th><th>最近一次</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in stats.largePayloads" :key="row.endpointId || 'none'">
                <td class="cell-ellipsis" :title="row.path">
                  {{ row.endpointName || row.endpointId || '—' }}
                  <span class="text-muted">{{ row.method }} {{ row.path }}</span>
                </td>
                <td class="num-col font-mono">{{ row.calls }}</td>
                <td class="num-col font-mono">{{ row.largeRequests }} / {{ row.largeResponses }}</td>
                <td class="num-col font-mono">{{ formatBytesLabel(row.maxRequestBytes ?? null) }}</td>
                <td class="num-col font-mono">{{ formatBytesLabel(row.maxResponseBytes ?? null) }}</td>
                <td class="num-col font-mono">{{ formatBytesLabel(row.avgResponseBytes ?? null) }}</td>
                <td class="font-mono text-muted cell-nowrap">{{ formatAuditTime(row.lastAt) || row.lastAt }}</td>
              </tr>
            </tbody>
          </table>
          <p v-else class="stats-empty">这段时间没有超过 {{ formatBytesLabel(stats.largePayloadThresholdBytes) }} 的报文。</p>
        </div>
      </template>
    </section>

    <!-- Main Content Area -->
    <section class="content-card">
      <!-- Loading State -->
      <div v-if="loading && !items.length" class="state-placeholder">
        <Loader2 :size="28" class="spin-animate text-muted" />
        <span>加载调用日志中...</span>
      </div>

      <!-- Error State -->
      <div v-else-if="loadError" class="state-placeholder error-box">
        <AlertTriangle :size="24" class="text-danger" />
        <span class="text-danger">{{ loadError }}</span>
        <button type="button" class="btn ghost btn-sm" @click="fetchLogs(currentPage)">
          重试
        </button>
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
              <th style="width: 150px">调用时间</th>
              <th style="width: 112px">应用</th>
              <th style="width: 132px">接口名称</th>
              <th>请求方法 / 完整路径</th>
              <th style="width: 72px">发布版本</th>
              <th style="width: 70px">结果</th>
              <th style="width: 66px">状态码</th>
              <th style="width: 72px">耗时</th>
              <th style="width: 100px">客户端</th>
              <th style="width: 66px; text-align: center">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in items" :key="item.id">
              <td class="font-mono text-muted cell-nowrap" :title="item.time">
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
              <td class="cell-nowrap">
                <span v-if="item.revisionLabel" class="rev-badge">{{ item.revisionLabel }}</span>
                <span v-else class="text-muted">—</span>
              </td>
              <td class="cell-nowrap">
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
                <span v-if="item.replayed" class="replay-badge" title="幂等重放：同一幂等键的重复请求，直接返回了第一次的结果，没有再执行">重放</span>
              </td>
              <td class="font-mono cell-nowrap" :title="`HTTP ${item.httpStatus ?? '—'}`">
                {{ item.httpStatus ?? '—' }}
              </td>
              <td class="font-mono text-muted cell-nowrap" :title="item.durationLabel">
                {{ item.durationLabel }}
              </td>
              <td class="font-mono text-muted cell-ellipsis" :title="item.clientAddress">
                {{ item.clientAddress || '—' }}
              </td>
              <td class="cell-nowrap" style="text-align: center">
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
          <span class="total-badge" :title="totalCapped ? '超过 1 万条只显示“1 万+”；缩小时间范围或筛选条件可得到精确数字' : undefined">共 <strong class="num">{{ totalLabel }}</strong> 条记录</span>
          <div class="page-size-selector">
            <select
              v-model.number="pageSize"
              class="page-size-select"
              aria-label="每页显示条数"
              @change="onPageSizeChange"
            >
              <option :value="10">10 条 / 页</option>
              <option :value="20">20 条 / 页</option>
              <option :value="50">50 条 / 页</option>
            </select>
          </div>
          <span v-if="totalCapped" class="page-range">第 {{ currentPage }} 页<template v-if="inCursorMode">（已超过前 1 万条，只能逐页翻）</template></span>
          <span v-else-if="totalPages > 1" class="page-range">第 {{ currentPage }} / {{ totalPages }} 页</span>
        </div>
        <div class="pagination-controls">
          <button
            type="button"
            class="pagination-nav-btn prev"
            :disabled="!canGoPrev || loading"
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
                :class="{ active: p === currentPage && !inCursorMode }"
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
            :disabled="!canGoNext || loading"
            @click="onNextPage"
            title="下一页"
          >
            <span>下一页</span> <ChevronRight :size="13" />
          </button>

          <div v-if="jumpablePages > 1" class="jump-box">
            <span>跳至</span>
            <input
              v-model="jumpPageInput"
              type="number"
              min="1"
              :max="jumpablePages"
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
          <div v-if="detailError" class="detail-error-card" role="alert">
            <AlertTriangle :size="18" class="text-danger" />
            <div class="detail-error-content">
              <span class="detail-error-title">读取失败</span>
              <p class="detail-error-text">{{ detailError }}</p>
            </div>
          </div>

          <!-- Error Alert Banner -->
          <div v-if="detailLog.failed" class="detail-error-card">
            <AlertTriangle :size="18" class="text-danger" />
            <div class="detail-error-content">
              <span class="detail-error-title">执行失败</span>
              <p class="detail-error-text">{{ detailLog.failureReason || '未提供具体错误信息' }}</p>
            </div>
          </div>

          <!-- Highlight Metric Bar -->
          <div class="detail-metric-bar">
            <div class="metric-item">
              <span class="metric-label">执行结果 / 业务码</span>
              <div class="metric-val-row">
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
                <span v-if="detailLog.code && detailLog.code !== '—'" class="result-code-chip">({{ detailLog.code }})</span>
              </div>
            </div>
            <div class="metric-item">
              <span class="metric-label">HTTP 状态码</span>
              <span
                class="metric-val font-mono"
                :class="{
                  'text-success': (detailLog.httpStatus ?? 0) >= 200 && (detailLog.httpStatus ?? 0) < 300,
                  'text-danger': (detailLog.httpStatus ?? 0) >= 400
                }"
              >
                {{ detailLog.httpStatus ?? '—' }}
              </span>
            </div>
            <div class="metric-item">
              <span class="metric-label">执行耗时</span>
              <span class="metric-val font-mono text-highlight">{{ detailLog.durationLabel }}</span>
            </div>
            <div class="metric-item">
              <span class="metric-label">{{ detailLog.returnedRows !== null || detailLog.affectedRows !== null ? '返回 / 影响行数' : '影响行数' }}</span>
              <span v-if="detailLog.returnedRows !== null || detailLog.affectedRows !== null" class="metric-val font-mono">
                {{ detailLog.returnedRows ?? '—' }} / {{ detailLog.affectedRows ?? '—' }}
              </span>
              <span v-else class="metric-val font-mono">{{ detailLog.rowOrAffectedCount ?? '—' }}</span>
            </div>
            <div class="metric-item">
              <span class="metric-label">生效版本</span>
              <div class="metric-val-row">
                <span v-if="detailLog.revisionLabel" class="rev-badge">{{ detailLog.revisionLabel }}</span>
                <span v-else class="text-muted">—</span>
              </div>
            </div>
          </div>

          <!-- Metadata KV Grid -->
          <section class="detail-section">
            <h4 class="section-title">请求基本信息</h4>
            <div class="kv-grid">
              <div class="kv-item">
                <span class="kv-label">所属应用</span>
                <span class="kv-value font-medium">{{ detailLog.appName || '—' }} <span class="text-muted font-normal">({{ detailLog.appCode || '—' }})</span></span>
              </div>
              <div class="kv-item">
                <span class="kv-label">调用时间</span>
                <span class="kv-value font-mono" :title="detailLog.time">
                  {{ formatAuditTime(detailLog.time) || detailLog.time }}
                </span>
              </div>
              <div class="kv-item col-2">
                <span class="kv-label">接口名称与完整路径</span>
                <div class="kv-value path-row">
                  <span class="font-medium endpoint-name-tag">{{ detailLog.endpointName || '—' }}</span>
                  <div class="path-mono-group">
                    <span :class="['method-badge', detailLog.method.toLowerCase()]">{{ detailLog.method }}</span>
                    <code class="path-mono">{{ detailLog.path }}</code>
                    <button type="button" class="btn-copy-icon" @click="doCopy(detailLog.path, 'path')" title="复制接口完整路径">
                      <Check v-if="copiedField === 'path'" :size="12" class="text-success" /><Copy v-else :size="12" />
                    </button>
                  </div>
                </div>
              </div>
              <div class="kv-item">
                <span class="kv-label">{{ forwardedPeer(detailLog) ? '真实客户端 IP' : '客户端地址' }}</span>
                <span class="kv-value font-mono">{{ detailLog.clientIp || detailLog.clientAddress || '—' }}</span>
              </div>
              <div v-if="forwardedPeer(detailLog)" class="kv-item">
                <span class="kv-label">直连地址（转发方）</span>
                <span class="kv-value font-mono">{{ detailLog.peerAddress }}</span>
              </div>
              <div v-if="detailLog.channel" class="kv-item">
                <span class="kv-label">来源入口</span>
                <span class="kv-value">{{ channelLabel(detailLog.channel) }}</span>
              </div>
              <div v-if="detailLog.mode" class="kv-item">
                <span class="kv-label">执行方式</span>
                <span class="kv-value">{{ MODE_LABELS[detailLog.mode] || detailLog.mode }}</span>
              </div>
              <div v-if="detailLog.transactionStatus" class="kv-item">
                <span class="kv-label">事务状态</span>
                <span class="kv-value">{{ transactionLabel(detailLog.transactionStatus) }}</span>
              </div>
              <div v-if="detailLog.errorCode" class="kv-item">
                <span class="kv-label">平台错误码</span>
                <span class="kv-value font-mono text-danger">{{ detailLog.errorCode }}</span>
              </div>
              <div v-if="detailLog.requestBytes !== null || detailLog.responseBytes !== null" class="kv-item">
                <span class="kv-label">请求 / 响应大小</span>
                <span class="kv-value font-mono">{{ formatBytesLabel(detailLog.requestBytes) }} / {{ formatBytesLabel(detailLog.responseBytes) }}</span>
              </div>
              <div v-if="detailLog.replayed || detailLog.idempotencyKeyHash" class="kv-item col-2">
                <span class="kv-label">幂等</span>
                <span class="kv-value">
                  <template v-if="detailLog.replayed">重放：直接返回了第一次调用的结果，没有再执行。</template>
                  <template v-else>带幂等键的调用。</template>
                  <span v-if="detailLog.idempotencyKeyHash" class="text-muted font-mono" title="幂等键的 SHA-256（不保存原值），原始调用与重放相同">
                    键摘要 {{ detailLog.idempotencyKeyHash.slice(0, 12) }}…
                  </span>
                </span>
              </div>
              <div v-if="detailLog.serverInstance" class="kv-item">
                <span class="kv-label">处理实例</span>
                <span class="kv-value font-mono">{{ detailLog.serverInstance }}</span>
              </div>
              <div v-if="detailLog.userAgent" class="kv-item col-2">
                <span class="kv-label">User-Agent</span>
                <span class="kv-value font-mono cell-break">{{ detailLog.userAgent }}</span>
              </div>
              <div v-if="detailLog.traceId" class="kv-item col-2">
                <span class="kv-label">链路追踪 ID (traceId)</span>
                <span class="kv-value font-mono code-copy-row">
                  <span>{{ detailLog.traceId }}</span>
                  <button type="button" class="btn-copy-icon" @click="doCopy(detailLog.traceId, 'traceId')" title="复制链路追踪 ID">
                    <Check v-if="copiedField === 'traceId'" :size="12" class="text-success" /><Copy v-else :size="12" />
                  </button>
                </span>
              </div>
              <div class="kv-item">
                <span class="kv-label">日志保存状态</span>
                <span class="kv-value">
                  <span class="durable-indicator" :class="{ ok: detailLog.durable === true, pending: detailLog.durable === false }"></span>
                  {{ detailLog.durable === true ? '已持久化保存' : detailLog.durable === false ? '等待保存中' : '未提供' }}
                </span>
              </div>
              <div class="kv-item col-2" v-if="detailLog.requestId">
                <span class="kv-label">请求 ID (requestId)</span>
                <span class="kv-value font-mono code-copy-row">
                  <span>{{ detailLog.requestId }}</span>
                  <button type="button" class="btn-copy-icon" @click="doCopy(detailLog.requestId, 'requestId')" title="复制请求 ID">
                    <Check v-if="copiedField === 'requestId'" :size="12" class="text-success" /><Copy v-else :size="12" />
                  </button>
                </span>
              </div>
              <div class="kv-item col-2" v-if="detailLog.errorId">
                <span class="kv-label">错误追踪 ID (errorId)</span>
                <span class="kv-value font-mono code-copy-row">
                  <span class="text-danger">{{ detailLog.errorId }}</span>
                  <button
                    type="button"
                    class="btn-copy-icon"
                    title="复制追踪 ID"
                    @click="doCopy(detailLog.errorId, 'errorId')"
                  >
                    <Check v-if="copiedField === 'errorId'" :size="12" class="text-success" /><Copy v-else :size="12" />
                  </button>
                </span>
              </div>
            </div>
          </section>

          <!-- Request Params Section (Desensitized) -->
          <section class="detail-section">
            <div class="section-header-inline">
              <div class="section-title-wrap">
                <h4 class="section-title">请求入参（已脱敏）</h4>
                <span class="safe-tag">敏感字段已掩码 ***</span>
              </div>
              <div class="section-actions-wrap">
                <div v-if="isStructuredAvailable(detailLog.params)" class="view-mode-tabs">
                  <button
                    type="button"
                    class="view-mode-btn"
                    :class="{ active: requestViewMode === 'code' }"
                    @click="requestViewMode = 'code'"
                  >代码 (JSON)</button>
                  <button
                    type="button"
                    class="view-mode-btn"
                    :class="{ active: requestViewMode === 'structure' }"
                    @click="requestViewMode = 'structure'"
                  >结构化数据</button>
                </div>
                <button
                  v-if="!detailLoading && detailLog.params !== undefined"
                  type="button"
                  class="btn ghost btn-xs"
                  title="下载请求入参 JSON"
                  @click="downloadPayload('request')"
                >下载</button>
                <button
                  v-if="detailLog.requestPreview === null"
                  type="button"
                  class="btn ghost btn-xs btn-copy-action"
                  @click="doCopy(formatJson(detailLog.params), 'params')"
                  title="复制请求入参"
                >
                  <Check v-if="copiedField === 'params'" :size="12" class="text-success" /><Copy v-else :size="12" />
                  <span>{{ copiedField === 'params' ? '已复制' : '复制' }}</span>
                </button>
              </div>
            </div>

            <div v-if="detailLoading" class="empty-code-card">
              <Loader2 :size="16" class="spin-animate text-muted" />
              <span>正在读取报文…</span>
            </div>

            <!-- Large payload preview (first 64 KB) -->
            <div v-else-if="detailLog.requestPreview !== null" class="payload-preview">
              <div v-if="detailLog.requestTruncated" class="payload-preview-notice">
                <AlertCircle :size="14" />
                <span>报文较大（{{ formatBytesLabel(detailLog.requestBytes) }}），已显示前 64 KB。</span>
                <button type="button" class="btn ghost btn-xs" :disabled="fullPayloadLoading" @click="loadFullDetail">
                  <Loader2 v-if="fullPayloadLoading" :size="12" class="spin-animate" />加载完整报文
                </button>
                <button type="button" class="btn ghost btn-xs" :disabled="fullPayloadLoading" @click="downloadPayload('request')">下载</button>
              </div>
              <pre class="code-block payload-preview-text">{{ detailLog.requestPreview }}</pre>
            </div>

            <!-- Structured View -->
            <div v-else-if="requestViewMode === 'structure' && isStructuredAvailable(detailLog.params)" class="structured-card-box">
              <table v-if="requestStructured.type === 'object'" class="structured-table">
                <thead>
                  <tr>
                    <th style="width: 34%;">入参名 (Param)</th>
                    <th style="width: 22%;">类型 (Type)</th>
                    <th>脱敏参数值 (Value)</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="entry in requestStructured.entries" :key="entry.key">
                    <td class="font-mono field-key">{{ entry.key }}</td>
                    <td><span class="type-pill" :class="entry.type">{{ entry.type }}</span></td>
                    <td class="font-mono field-val">{{ entry.value }}</td>
                  </tr>
                </tbody>
              </table>
              <div v-else-if="requestStructured.type === 'table'" class="structured-table-scroll">
                <table class="structured-table">
                  <thead>
                    <tr>
                      <th v-for="col in requestStructured.columns" :key="col">{{ col }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(row, rIdx) in requestStructured.rows" :key="rIdx">
                      <td v-for="col in requestStructured.columns" :key="col" class="font-mono field-val">
                        {{ formatTableCell(row, col) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- Code Highlighting View -->
            <div v-else class="code-viewer-container">
              <pre class="code-block sr-only"><code>{{ formatJson(detailLog.params) }}</code></pre>
              <div class="code-editor-surface" role="region" aria-label="请求入参 JSON">
                <div class="code-line-rows">
                  <div
                    v-for="(tokens, lineIdx) in requestHighlightedLines"
                    :key="lineIdx"
                    class="code-line-row"
                  >
                    <span class="line-number" aria-hidden="true">{{ lineIdx + 1 }}</span>
                    <span class="line-content">
                      <template v-if="tokens.length === 0">&#8203;</template>
                      <span
                        v-for="(token, tIdx) in tokens"
                        :key="tIdx"
                        :class="token.kind ? `tok-${token.kind}` : ''"
                      >{{ token.text }}</span>
                    </span>
                  </div>
                </div>
              </div>
            </div>
          </section>

          <!-- Response Body Section (Desensitized) -->
          <section class="detail-section">
            <div class="section-header-inline">
              <div class="section-title-wrap">
                <h4 class="section-title">返回报文（已脱敏）</h4>
                <span class="safe-tag">敏感字段已掩码 ***</span>
              </div>
              <div class="section-actions-wrap">
                <div v-if="isStructuredAvailable(resolvedResponseBody(detailLog))" class="view-mode-tabs">
                  <button
                    type="button"
                    class="view-mode-btn"
                    :class="{ active: responseViewMode === 'code' }"
                    @click="responseViewMode = 'code'"
                  >代码 (JSON)</button>
                  <button
                    type="button"
                    class="view-mode-btn"
                    :class="{ active: responseViewMode === 'structure' }"
                    @click="responseViewMode = 'structure'"
                  >结构化数据</button>
                </div>
                <button
                  v-if="!detailLoading && detailLog.responseBody !== undefined"
                  type="button"
                  class="btn ghost btn-xs"
                  title="下载返回报文 JSON"
                  @click="downloadPayload('response')"
                >下载</button>
                <button
                  v-if="detailLog.responseBody !== undefined"
                  type="button"
                  class="btn ghost btn-xs btn-copy-action"
                  :disabled="detailLog.responseBody === undefined"
                  @click="doCopy(formatResponseBodyText(resolvedResponseBody(detailLog)), 'responseBody')"
                  title="复制返回报文"
                >
                  <Check v-if="copiedField === 'responseBody'" :size="12" class="text-success" /><Copy v-else :size="12" />
                  <span>{{ copiedField === 'responseBody' ? '已复制' : '复制' }}</span>
                </button>
              </div>
            </div>

            <div v-if="detailLoading" class="empty-code-card">
              <Loader2 :size="16" class="spin-animate text-muted" />
              <span>正在读取报文…</span>
            </div>

            <!-- Large payload preview (first 64 KB) -->
            <div v-else-if="detailLog.responsePreview !== null" class="payload-preview">
              <div v-if="detailLog.responseTruncated" class="payload-preview-notice">
                <AlertCircle :size="14" />
                <span>报文较大（{{ formatBytesLabel(detailLog.responseBytes) }}），已显示前 64 KB。</span>
                <button type="button" class="btn ghost btn-xs" :disabled="fullPayloadLoading" @click="loadFullDetail">
                  <Loader2 v-if="fullPayloadLoading" :size="12" class="spin-animate" />加载完整报文
                </button>
                <button type="button" class="btn ghost btn-xs" :disabled="fullPayloadLoading" @click="downloadPayload('response')">下载</button>
              </div>
              <pre class="code-block payload-preview-text">{{ detailLog.responsePreview }}</pre>
            </div>

            <!-- Missing Response Body Placeholder -->
            <div v-else-if="detailLog.responseBody === undefined" class="empty-code-card">
              <AlertCircle :size="16" class="text-muted" />
              <span>该调用未采集返回报文</span>
            </div>

            <!-- Structured View -->
            <div v-else-if="responseViewMode === 'structure' && isStructuredAvailable(resolvedResponseBody(detailLog))" class="structured-card-box">
              <table v-if="responseStructured.type === 'object'" class="structured-table">
                <thead>
                  <tr>
                    <th style="width: 34%;">字段名 (Field)</th>
                    <th style="width: 22%;">类型 (Type)</th>
                    <th>返回脱敏值 (Value)</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="entry in responseStructured.entries" :key="entry.key">
                    <td class="font-mono field-key">{{ entry.key }}</td>
                    <td><span class="type-pill" :class="entry.type">{{ entry.type }}</span></td>
                    <td class="font-mono field-val">{{ entry.value }}</td>
                  </tr>
                </tbody>
              </table>
              <div v-else-if="responseStructured.type === 'table'" class="structured-table-scroll">
                <table class="structured-table">
                  <thead>
                    <tr>
                      <th v-for="col in responseStructured.columns" :key="col">{{ col }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="(row, rIdx) in responseStructured.rows" :key="rIdx">
                      <td v-for="col in responseStructured.columns" :key="col" class="font-mono field-val">
                        {{ formatTableCell(row, col) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- Code Highlighting View -->
            <div v-else class="code-viewer-container">
              <pre class="code-block sr-only"><code>{{ formatResponseBodyText(resolvedResponseBody(detailLog)) }}</code></pre>
              <div class="code-editor-surface" role="region" aria-label="返回报文 JSON">
                <div class="code-line-rows">
                  <div
                    v-for="(tokens, lineIdx) in responseHighlightedLines"
                    :key="lineIdx"
                    class="code-line-row"
                  >
                    <span class="line-number" aria-hidden="true">{{ lineIdx + 1 }}</span>
                    <span class="line-content">
                      <template v-if="tokens.length === 0">&#8203;</template>
                      <span
                        v-for="(token, tIdx) in tokens"
                        :key="tIdx"
                        :class="token.kind ? `tok-${token.kind}` : ''"
                      >{{ token.text }}</span>
                    </span>
                  </div>
                </div>
              </div>
            </div>
          </section>

          <!-- Full Record JSON -->
          <section class="detail-section">
            <details class="full-json-details">
              <summary class="full-json-summary">查看完整日志对象 JSON</summary>
              <div class="code-viewer-container raw-json-viewer">
                <pre class="code-block sr-only"><code>{{ formatJson(detailLog) }}</code></pre>
                <div class="code-editor-surface" role="region" aria-label="完整日志对象 JSON">
                  <div class="code-line-rows">
                    <div
                      v-for="(tokens, lineIdx) in fullJsonHighlightedLines"
                      :key="lineIdx"
                      class="code-line-row"
                    >
                      <span class="line-number" aria-hidden="true">{{ lineIdx + 1 }}</span>
                      <span class="line-content">
                        <template v-if="tokens.length === 0">&#8203;</template>
                        <span
                          v-for="(token, tIdx) in tokens"
                          :key="tIdx"
                          :class="token.kind ? `tok-${token.kind}` : ''"
                        >{{ token.text }}</span>
                      </span>
                    </div>
                  </div>
                </div>
              </div>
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
.top-actions .btn.active {
  color: #0052d9;
  border-color: #0052d9;
}

.replay-badge {
  margin-left: 4px;
  padding: 1px 6px;
  font-size: 11px;
  color: #6d28d9;
  background: #f5f3ff;
  border: 1px solid #ddd6fe;
  border-radius: 4px;
}

.stats-card {
  margin-bottom: 16px;
  padding: 16px;
  background: #fff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
}

.stats-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.stats-title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: #0f172a;
}

.stats-range,
.stats-note {
  margin: 4px 0 0;
  font-size: 12px;
  color: #64748b;
}

.stats-block + .stats-block {
  margin-top: 16px;
  padding-top: 16px;
  border-top: 1px dashed #e2e8f0;
}

.stats-subtitle {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: #0f172a;
}

.stats-total {
  margin-left: 6px;
  font-weight: 400;
  color: #64748b;
}

.reason-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin: 10px 0;
}

.reason-chip {
  padding: 3px 8px;
  font-size: 12px;
  color: #334155;
  background: #f1f5f9;
  border-radius: 999px;
}

.stats-table {
  width: 100%;
  margin-top: 8px;
  font-size: 12.5px;
  border-collapse: collapse;
  table-layout: fixed;
}

.stats-table th,
.stats-table td {
  padding: 6px 8px;
  text-align: left;
  border-bottom: 1px solid #f1f5f9;
}

.stats-table th {
  font-weight: 600;
  color: #475569;
  background: #f8fafc;
}

.stats-table .num-col {
  text-align: right;
}

.code-tag {
  font-size: 11px;
  color: #64748b;
}

.stats-empty {
  margin: 8px 0 0;
  font-size: 12.5px;
  color: #64748b;
}

.stats-error {
  font-size: 12.5px;
  color: #b91c1c;
}

.range-hint {
  margin: 8px 0 0;
  font-size: 12px;
  color: #64748b;
}

.status-input-wrap {
  width: 92px;
}

.select-wrapper.narrow-plus {
  width: 132px;
}

.lookup-filter-group {
  flex: 1;
  min-width: 240px;
}

.payload-preview-notice {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
  padding: 8px 10px;
  font-size: 12.5px;
  color: #92400e;
  background: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 6px;
}

.status-input {
  width: 100%;
}

.payload-preview-text {
  margin: 0;
  padding: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.6;
  color: #0f172a;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  max-height: 420px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-all;
}

.cell-break {
  word-break: break-all;
}

.persistence-warning {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  background: #fefce8;
  border: 1px solid #fde047;
  color: #713f12;
  padding: 10px 14px;
  border-radius: 8px;
  margin-bottom: 16px;
  font-size: 13px;
  line-height: 1.5;
}

.persistence-warning .warn-icon {
  color: #ca8a04;
  flex-shrink: 0;
  margin-top: 2px;
}

.persistence-warning .warn-text {
  font-weight: 500;
}

.metadata-notice {
  display: flex;
  align-items: center;
  gap: 8px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  color: #64748b;
  padding: 8px 12px;
  border-radius: 6px;
  margin-bottom: 16px;
  font-size: 12.5px;
}

.notice-icon {
  color: #94a3b8;
  flex-shrink: 0;
}

.pending-log-badge {
  display: inline-block;
  font-size: 10.5px;
  color: #b45309;
  background: #fef3c7;
  border: 1px solid #fde68a;
  border-radius: 4px;
  padding: 1px 5px;
  margin-left: 6px;
  font-weight: 600;
  vertical-align: middle;
}

.call-logs-page {
  padding: 24px;
  display: flex;
  flex-direction: column;
  gap: 20px;
  max-width: 1440px;
  margin: 0 auto;
  width: 100%;
}

.page-top-bar {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.title-group {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}

.icon-wrap {
  width: 38px;
  height: 38px;
  border-radius: 8px;
  background: #eff6ff;
  color: #0052d9;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.title-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.page-title {
  font-size: 20px;
  font-weight: 600;
  color: #0f172a;
  margin: 0;
}

.hub-badge {
  font-size: 11px;
  font-weight: 500;
  color: #64748b;
  background: #f1f5f9;
  border: 1px solid #e2e8f0;
  padding: 1px 6px;
  border-radius: 4px;
}

.page-desc {
  font-size: 13px;
  color: #64748b;
  margin: 4px 0 0;
}

.top-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.filter-toolbar {
  display: flex;
  flex-direction: column;
  gap: 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  padding: 12px 16px;
  border-radius: 8px;
}

.filter-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.secondary-row {
  padding-top: 10px;
  border-top: 1px dashed #e2e8f0;
}

.filter-group {
  display: flex;
  align-items: center;
  gap: 8px;
}

.filter-label {
  font-size: 12.5px;
  font-weight: 600;
  color: #475569;
  white-space: nowrap;
}

.select-wrapper {
  width: 200px;
}

.select-wrapper.col-app {
  width: 210px;
}

.select-wrapper.col-endpoint {
  width: 220px;
}

.select-wrapper.narrow {
  width: 116px;
}

.filter-select {
  width: 100%;
  display: block;
}

.filter-select :deep(.ui-select-trigger) {
  height: 32px;
  padding: 0 10px;
  background: #fff;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  font-size: 13px;
}

.filter-select:not(.is-open) :deep(.ui-select-trigger:hover:not(:disabled)) {
  border-color: #94a3b8;
  background: #fff;
}

.filter-select.is-open :deep(.ui-select-trigger),
.filter-select :deep(.ui-select-trigger:focus-within) {
  border-color: #0052d9;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.12);
  background: #fff;
}

.time-range-group {
  flex-wrap: wrap;
}

.time-inputs-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
}

.time-sep {
  font-size: 12px;
  color: #64748b;
}

.input-with-clear {
  position: relative;
  display: flex;
  align-items: center;
}

.filter-input {
  height: 32px;
  padding: 0 26px 0 10px;
  font-size: 13px;
  color: #0f172a;
  background: #fff;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  outline: none;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.filter-input:hover {
  border-color: #94a3b8;
}

.filter-input:focus {
  border-color: #0052d9;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.12);
}

.filter-input::placeholder {
  color: #94a3b8;
}

.input-clear-btn {
  position: absolute;
  right: 6px;
  top: 50%;
  transform: translateY(-50%);
  width: 18px;
  height: 18px;
  border: none;
  border-radius: 50%;
  background: transparent;
  color: #94a3b8;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  padding: 0;
  transition: all 0.15s ease;
}

.input-clear-btn:hover {
  background: #f1f5f9;
  color: #475569;
}

.time-input {
  width: 176px;
  padding: 0 8px;
  font-family: ui-monospace, monospace;
  font-size: 12px;
}

.time-presets {
  display: flex;
  align-items: center;
  gap: 4px;
}

.preset-chip {
  height: 26px;
  padding: 0 8px;
  font-size: 11.5px;
  font-weight: 500;
  color: #475569;
  background: #fff;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  cursor: pointer;
  white-space: nowrap;
  transition: all 0.15s ease;
}

.preset-chip:hover {
  color: #0052d9;
  border-color: #93c5fd;
  background: #eff6ff;
}

.preset-chip.active {
  color: #0052d9;
  border-color: #3b82f6;
  background: #eff6ff;
  font-weight: 600;
}

.preset-chip.clear-chip {
  color: #64748b;
  border-style: dashed;
}

.preset-chip.clear-chip:hover {
  color: #dc2626;
  border-color: #fca5a5;
  background: #fef2f2;
}

.payload-filter-group {
  flex: 1;
  min-width: 210px;
}

.payload-input-wrap {
  width: 100%;
}

.payload-keyword-input {
  width: 100%;
  min-width: 150px;
}

.filter-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-left: auto;
}

.filter-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 32px;
  padding: 0 12px;
  white-space: nowrap;
}

.content-card {
  background: #fff;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  overflow: hidden;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.04);
  display: flex;
  flex-direction: column;
}

.table-scroll {
  overflow-x: auto;
  overflow-y: auto;
  max-height: calc(100vh - 360px);
  min-height: 280px;
  position: relative;
}

.table-scroll::-webkit-scrollbar {
  width: 6px;
  height: 6px;
}

.table-scroll::-webkit-scrollbar-track {
  background: #f8fafc;
}

.table-scroll::-webkit-scrollbar-thumb {
  background: #cbd5e1;
  border-radius: 4px;
}

.table-scroll::-webkit-scrollbar-thumb:hover {
  background: #94a3b8;
}

.call-logs-table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 13px;
  text-align: left;
}

.call-logs-table th {
  position: sticky;
  top: 0;
  z-index: 10;
  background: #f8fafc;
  color: #475569;
  font-weight: 600;
  padding: 10px 10px;
  border-bottom: 1px solid #e2e8f0;
  white-space: nowrap;
  box-shadow: 0 1px 0 #e2e8f0;
}

.call-logs-table td {
  padding: 11px 10px;
  border-bottom: 1px solid #f1f5f9;
  color: #1e293b;
  vertical-align: middle;
}

.call-logs-table tbody tr:hover {
  background: #f8fafc;
}

.cell-nowrap {
  white-space: nowrap;
}

.cell-ellipsis {
  max-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.method-badge {
  display: inline-block;
  font-size: 10.5px;
  font-weight: 700;
  padding: 2px 5px;
  border-radius: 4px;
  text-transform: uppercase;
  font-family: ui-monospace, monospace;
}

.method-badge.post {
  background: #dbeafe;
  color: #1d4ed8;
}

.method-badge.get {
  background: #dcfce7;
  color: #15803d;
}

.method-badge.put {
  background: #fef3c7;
  color: #b45309;
}

.method-badge.delete {
  background: #fee2e2;
  color: #b91c1c;
}

.path-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.path-mono {
  font-family: ui-monospace, monospace;
  font-size: 12px;
  background: #f1f5f9;
  padding: 2px 6px;
  border-radius: 4px;
  color: #334155;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 240px;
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
  display: inline-block;
}

.log-status-pill {
  display: inline-flex;
  align-items: center;
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 12px;
  line-height: 1.3;
}

.log-status-pill.success {
  background: #dcfce7;
  color: #15803d;
}

.log-status-pill.failed {
  background: #fee2e2;
  color: #b91c1c;
}

.log-status-pill.unknown {
  background: #f1f5f9;
  color: #64748b;
}

/* Pagination bar */
.logs-pagination-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  background: #fafbfc;
  border-top: 1px solid #e2e8f0;
  font-size: 13px;
}

.pagination-info {
  display: flex;
  align-items: center;
  gap: 12px;
  color: #64748b;
}

.total-badge .num {
  color: #0f172a;
  font-weight: 600;
}

.page-size-selector {
  display: inline-flex;
  align-items: center;
}

.page-size-select {
  height: 26px;
  background-color: #f1f5f9;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 500;
  color: #334155;
  padding: 0 22px 0 8px;
  cursor: pointer;
  outline: none;
  transition: all 0.15s ease;
  appearance: none;
  -webkit-appearance: none;
  background-image: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='12' height='12' viewBox='0 0 24 24' fill='none' stroke='%2364748b' stroke-width='2' stroke-linecap='round' stroke-linejoin='round'%3E%3Cpath d='m6 9 6 6 6-6'/%3E%3C/svg%3E");
  background-repeat: no-repeat;
  background-position: right 6px center;
}

.page-size-select:hover {
  border-color: #cbd5e1;
  background-color: #ffffff;
}

.page-size-select:focus {
  border-color: #0052d9;
  background-color: #ffffff;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.1);
}

.page-range {
  font-size: 12px;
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
  height: 28px;
  padding: 0 10px;
  font-size: 12px;
  background: #fff;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  color: #334155;
  cursor: pointer;
  transition: all 0.15s ease;
}

.pagination-nav-btn:hover:not(:disabled) {
  background: #f8fafc;
  border-color: #94a3b8;
  color: #0f172a;
}

.pagination-nav-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.page-numbers {
  display: flex;
  align-items: center;
  gap: 4px;
}

.page-num-btn {
  min-width: 28px;
  height: 28px;
  padding: 0 6px;
  font-size: 12px;
  background: #fff;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  color: #334155;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: all 0.15s ease;
}

.page-num-btn:hover:not(:disabled) {
  background: #f8fafc;
  border-color: #94a3b8;
}

.page-num-btn.active {
  background: #0052d9;
  border-color: #0052d9;
  color: #fff;
  font-weight: 600;
}

.page-ellipsis {
  padding: 0 4px;
  color: #94a3b8;
  font-size: 12px;
}

.jump-box {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-left: 8px;
  font-size: 12px;
  color: #64748b;
}

.jump-input {
  width: 44px;
  height: 28px;
  padding: 0 6px;
  font-size: 12px;
  text-align: center;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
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
  width: 720px;
  max-width: 95vw;
  height: 100%;
  background: #fff;
  display: flex;
  flex-direction: column;
  box-shadow: -8px 0 32px rgba(15, 23, 42, 0.18);
  animation: slideLeft 0.2s ease-out;
}

.detail-metric-bar {
  display: grid;
  grid-template-columns: repeat(5, 1fr);
  gap: 8px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  padding: 12px 14px;
}

.metric-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.metric-item .rev-badge {
  align-self: flex-start;
  max-width: max-content;
  margin-top: 2px;
}

.metric-label {
  font-size: 11px;
  color: #64748b;
  font-weight: 500;
  white-space: nowrap;
}

.metric-val {
  font-size: 13px;
  font-weight: 600;
  color: #0f172a;
}

.metric-val-row {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.metric-val.text-highlight {
  color: #0052d9;
}

.metric-val.text-success {
  color: #16a34a !important;
  font-weight: 700;
}

.metric-val.text-danger {
  color: #dc2626 !important;
  font-weight: 700;
}

.durable-indicator {
  display: inline-block;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #94a3b8;
  margin-right: 4px;
}

.durable-indicator.ok {
  background: #16a34a;
  box-shadow: 0 0 0 2px rgba(22, 163, 74, 0.2);
}

.durable-indicator.pending {
  background: #d97706;
  box-shadow: 0 0 0 2px rgba(217, 119, 6, 0.2);
}

.code-copy-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.section-title-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
}

.section-actions-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
}

.view-mode-tabs {
  display: inline-flex;
  align-items: center;
  background: #f1f5f9;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 2px;
  gap: 2px;
}

.view-mode-btn {
  font-size: 11px;
  padding: 2px 8px;
  border: 0;
  background: transparent;
  color: #64748b;
  border-radius: 4px;
  cursor: pointer;
  transition: all 0.15s ease;
  font-weight: 500;
}

.view-mode-btn:hover {
  color: #0f172a;
}

.view-mode-btn.active {
  background: #fff;
  color: #0052d9;
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08);
}

.btn-copy-action {
  font-size: 11px;
  padding: 2px 7px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
}

.path-mono-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  background: #f1f5f9;
  padding: 2px 6px;
  border-radius: 4px;
  border: 1px solid #e2e8f0;
}

.endpoint-name-tag {
  color: #0f172a;
  margin-right: 6px;
}

/* Structured Preview Box */
.structured-card-box {
  background: #fff;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  overflow: hidden;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.03);
}

.structured-table-scroll {
  overflow-x: auto;
  max-height: 280px;
}

.structured-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
  text-align: left;
}

.structured-table th {
  background: #f8fafc;
  color: #475569;
  font-weight: 600;
  padding: 8px 12px;
  border-bottom: 1px solid #e2e8f0;
  white-space: nowrap;
}

.structured-table td {
  padding: 8px 12px;
  border-bottom: 1px solid #f1f5f9;
  color: #1e293b;
  vertical-align: middle;
}

.structured-table tbody tr:hover {
  background: #f8fafc;
}

.field-key {
  color: #0f172a;
  font-weight: 600;
}

.field-val {
  color: #334155;
  word-break: break-all;
}

.type-pill {
  font-size: 10px;
  font-family: ui-monospace, monospace;
  padding: 1px 5px;
  border-radius: 3px;
  font-weight: 600;
  text-transform: lowercase;
}

.type-pill.string {
  background: #fef3c7;
  color: #b45309;
}

.type-pill.number {
  background: #ffedd5;
  color: #c2410c;
}

.type-pill.boolean {
  background: #ede9fe;
  color: #6d28d9;
}

.type-pill.object {
  background: #e0f2fe;
  color: #0369a1;
}

.type-pill.array {
  background: #f3e8ff;
  color: #7e22ce;
}

.type-pill.null {
  background: #f1f5f9;
  color: #64748b;
}

/* Code Highlighting Container */
.code-viewer-container {
  background: #090e1a;
  border: 1px solid #1e293b;
  border-radius: 8px;
  overflow: auto;
  max-height: 280px;
}

.code-viewer-container.raw-json-viewer {
  max-height: 220px;
  margin-top: 8px;
}

.code-editor-surface {
  min-width: 100%;
  width: max-content;
  padding: 8px 0;
}

.code-line-rows {
  display: flex;
  flex-direction: column;
  min-width: 100%;
}

.code-line-row {
  display: flex;
  align-items: baseline;
  min-height: 20px;
  line-height: 20px;
  font-family: 'JetBrains Mono', 'Fira Code', ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  transition: background-color 0.1s ease;
}

.code-line-row:hover {
  background-color: rgba(255, 255, 255, 0.04);
}

.line-number {
  flex-shrink: 0;
  width: 36px;
  padding-right: 10px;
  text-align: right;
  color: #475569;
  user-select: none;
  font-size: 11px;
  border-right: 1px solid rgba(255, 255, 255, 0.08);
  margin-right: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.code-line-row:hover .line-number {
  color: #94a3b8;
}

.line-content {
  flex: 1;
  white-space: pre;
  color: #e2e8f0;
  padding-right: 16px;
}

/* Syntax Highlighting Tokens */
.tok-property {
  color: #38bdf8;
  font-weight: 600;
}

.tok-string {
  color: #4ade80;
}

.tok-number {
  color: #fb923c;
}

.tok-literal {
  color: #c084fc;
  font-weight: 600;
}

.tok-punctuation {
  color: #94a3b8;
}

.empty-code-card {
  display: flex;
  align-items: center;
  gap: 8px;
  background: #f8fafc;
  border: 1px dashed #cbd5e1;
  border-radius: 8px;
  padding: 16px;
  color: #64748b;
  font-size: 12.5px;
}

.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border-width: 0;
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
  border-radius: 8px;
  padding: 14px;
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
}

.dialog-close-btn {
  background: transparent;
  border: 0;
  cursor: pointer;
  color: #64748b;
  padding: 4px;
  border-radius: 4px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.dialog-close-btn:hover {
  background: #f1f5f9;
  color: #0f172a;
}

.text-blue {
  color: #0052d9;
}

.text-muted {
  color: #94a3b8;
}

.text-danger {
  color: #dc2626;
}

.text-success {
  color: #16a34a;
}

.font-mono {
  font-family: ui-monospace, monospace;
}

.font-medium {
  font-weight: 500;
}

.font-normal {
  font-weight: 400;
}

.spin-animate {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
</style>
