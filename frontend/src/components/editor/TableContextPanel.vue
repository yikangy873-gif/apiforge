<script setup lang="ts">
import { computed, ref, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { Database, Plus, ChevronDown, ChevronRight, RefreshCw, X, Search, Loader2, KeyRound, Link2 } from 'lucide-vue-next'
import { createTableMetadataClient } from '../../api/tableMetadata'
import { mergeTableContext, tableKey, updateSqlTableReferences, type CatalogTable, type ContextTable, type SqlTableAnalysis, type SqlTableReference, type TableSelection, type TableStructure } from '../../tableContext'

defineOptions({ inheritAttrs: false })
const props = defineProps<{ datasourceId: string | null; datasourceSchema?: string; sql: string; modelValue: TableSelection[] }>()
const emit = defineEmits<{ 'update:modelValue': [value: TableSelection[]] }>()
const active = ref(false)
let client = createTableMetadataClient()
let sourceVersion = 0
let analysisVersion = 0
let catalogVersion = 0
let sqlTimer: ReturnType<typeof setTimeout> | undefined
const MAX_SQL_ANALYSIS_CACHE = 100
const sqlReferences = ref<SqlTableReference[]>([])
const sqlAnalysisCache = new Map<string, SqlTableAnalysis>()
const analysisBusy = ref(false)
const analysisMessage = ref('')
const analysisState = ref('valid')
const structures = ref<Record<string, TableStructure>>({})
const detailErrors = ref<Record<string, string>>({})
const detailBusy = ref<Record<string, boolean>>({})
const structureCooldownTimers = new Map<string, ReturnType<typeof setTimeout>>()
const structureCooldownUntil = ref<Record<string, number>>({})

function setStructureCooldown(key: string, ms = 5000) {
  const until = Date.now() + ms
  structureCooldownUntil.value = { ...structureCooldownUntil.value, [key]: until }
  const existing = structureCooldownTimers.get(key)
  if (existing) clearTimeout(existing)
  const timer = setTimeout(() => {
    structureCooldownUntil.value = { ...structureCooldownUntil.value, [key]: 0 }
    structureCooldownTimers.delete(key)
  }, ms)
  structureCooldownTimers.set(key, timer)
}

function clearStructureCooldowns() {
  structureCooldownTimers.forEach(t => clearTimeout(t))
  structureCooldownTimers.clear()
  structureCooldownUntil.value = {}
}

const isStructureCoolingDown = (key: string) => (structureCooldownUntil.value[key] || 0) > Date.now()
const getStructureCooldownRemaining = (key: string) => {
  const until = structureCooldownUntil.value[key] || 0
  return until > Date.now() ? Math.max(1, Math.ceil((until - Date.now()) / 1000)) : 0
}

const globalRefreshCooldownUntil = ref(0)
let globalRefreshTimer: ReturnType<typeof setTimeout> | undefined

function setGlobalRefreshCooldown(ms = 5000) {
  globalRefreshCooldownUntil.value = Date.now() + ms
  if (globalRefreshTimer) clearTimeout(globalRefreshTimer)
  globalRefreshTimer = setTimeout(() => {
    globalRefreshCooldownUntil.value = 0
    globalRefreshTimer = undefined
  }, ms)
}

function clearGlobalRefreshCooldown() {
  if (globalRefreshTimer) clearTimeout(globalRefreshTimer)
  globalRefreshTimer = undefined
  globalRefreshCooldownUntil.value = 0
}

const isGlobalCoolingDown = computed(() => globalRefreshCooldownUntil.value > Date.now())
const globalCooldownRemaining = computed(() => {
  const diff = globalRefreshCooldownUntil.value - Date.now()
  return diff > 0 ? Math.max(1, Math.ceil(diff / 1000)) : 0
})

const catalogRefreshCooldownUntil = ref(0)
let catalogRefreshTimer: ReturnType<typeof setTimeout> | undefined

function setCatalogRefreshCooldown(ms = 5000) {
  catalogRefreshCooldownUntil.value = Date.now() + ms
  if (catalogRefreshTimer) clearTimeout(catalogRefreshTimer)
  catalogRefreshTimer = setTimeout(() => {
    catalogRefreshCooldownUntil.value = 0
    catalogRefreshTimer = undefined
  }, ms)
}

function clearCatalogRefreshCooldown() {
  if (catalogRefreshTimer) clearTimeout(catalogRefreshTimer)
  catalogRefreshTimer = undefined
  catalogRefreshCooldownUntil.value = 0
}

const isCatalogCoolingDown = computed(() => catalogRefreshCooldownUntil.value > Date.now())
const catalogCooldownRemaining = computed(() => {
  const diff = catalogRefreshCooldownUntil.value - Date.now()
  return diff > 0 ? Math.max(1, Math.ceil(diff / 1000)) : 0
})

function formatFetchedAt(raw?: string | null): string {
  if (!raw) return ''
  const trimmed = raw.trim()
  if (!trimmed) return ''
  if (/^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}$/.test(trimmed)) return trimmed
  try {
    const d = new Date(trimmed)
    if (isNaN(d.getTime())) return trimmed
    const pad = (n: number) => String(n).padStart(2, '0')
    const year = d.getFullYear()
    const month = pad(d.getMonth() + 1)
    const day = pad(d.getDate())
    const hours = pad(d.getHours())
    const minutes = pad(d.getMinutes())
    const seconds = pad(d.getSeconds())
    return `${year}-${month}-${day} ${hours}:${minutes}:${seconds}`
  } catch {
    return trimmed
  }
}
const catalogFilterChanged = ref(false)
const expanded = ref<string[]>([])
const fieldSearch = ref<Record<string, string>>({})
const rows = computed(() => props.datasourceId ? mergeTableContext(props.modelValue, sqlReferences.value, structures.value, props.datasourceSchema || '') : [])
const sqlCount = computed(() => rows.value.filter(row => row.sql).length)
const manualCount = computed(() => rows.value.filter(row => row.manual).length)
const errorMessage = (error: unknown) => error instanceof Error ? error.message : '读取失败，请稍后重试'
const roleLabel = (role: string) => ({ from: '主查询', select: '查询', read: '查询', write: '写入目标', join: '关联', subquery: '子查询', insert: '写入', update: '更新', delete: '删除', target: '写入目标', source: '数据来源', read_source: '数据来源', write_target: '写入目标' }[role.toLowerCase()] || role)
const rowKey = (row: TableSelection) => tableKey(row)
const isExpanded = (row: ContextTable) => [rowKey(row), ...row.requestKeys].some(key => expanded.value.includes(key))
const isBusy = (row: ContextTable) => [rowKey(row), ...row.requestKeys].some(key => detailBusy.value[key])
const rowError = (row: ContextTable) => [rowKey(row), ...row.requestKeys].map(key => detailErrors.value[key]).find(Boolean)
const visibleColumns = (row: ContextTable) => {
  const search = (fieldSearch.value[rowKey(row)] || '').trim().toLowerCase()
  return (row.structure?.columns || []).filter(column => !search || `${column.name} ${column.comment || ''}`.toLowerCase().includes(search))
}

const quickInputTable = ref('')
const quickBusy = ref(false)
const quickLimitNotice = ref('')
const selectionLimit = 100

function parseTableName(raw: string, defaultSchema?: string): TableSelection | null {
  const text = (raw || '').trim()
  if (!text) return null
  const dotIndex = text.indexOf('.')
  if (dotIndex > 0 && dotIndex < text.length - 1) {
    const s = text.slice(0, dotIndex).replace(/^["'`]|["'`]$/g, '').trim()
    const n = text.slice(dotIndex + 1).replace(/^["'`]|["'`]$/g, '').trim()
    if (n) return { schema: s, name: n }
  }
  const n = text.replace(/^["'`]|["'`]$/g, '').trim()
  if (!n) return null
  const s = defaultSchema ?? props.datasourceSchema ?? ''
  return { schema: s, name: n }
}

async function addQuickTable() {
  if (quickBusy.value) return
  quickLimitNotice.value = ''
  const parsed = parseTableName(quickInputTable.value, props.datasourceSchema || '')
  if (!parsed || !props.datasourceId) return
  const key = tableKey(parsed)

  const alreadySelected = props.modelValue.some(t => tableKey(t) === key)
  if (!alreadySelected && props.modelValue.length >= selectionLimit) {
    quickLimitNotice.value = `最多选择 ${selectionLimit} 张表，已达到上限`
    return
  }

  quickBusy.value = true
  const source = sourceVersion
  const datasourceId = props.datasourceId
  try {
    if (!alreadySelected) {
      emit('update:modelValue', [...props.modelValue, parsed])
    }
    quickInputTable.value = ''
    expanded.value = [...new Set([...expanded.value, key])]

    // 已选已读结构不要重复读
    if (!structures.value[key]) {
      await loadStructure(parsed)
    }
  } finally {
    await nextTick()
    if (source === sourceVersion && active.value && datasourceId === props.datasourceId) {
      quickBusy.value = false
    }
  }
}

async function analyzeSql(version = ++analysisVersion) {
  if (!props.datasourceId || !active.value) return
  const source = sourceVersion
  const text = props.sql.trim()
  if (!text) {
    sqlReferences.value = []; analysisMessage.value = ''; analysisState.value = 'valid'; analysisBusy.value = false
    return
  }

  // 相同 SQL 成功分析结果复用，避免重复请求
  const cached = sqlAnalysisCache.get(text)
  if (cached) {
    sqlReferences.value = updateSqlTableReferences(sqlReferences.value, cached)
    analysisState.value = cached.status
    analysisMessage.value = cached.message || (cached.status !== 'valid' ? 'SQL 尚未完整，暂时保留上次识别结果' : '')
    analysisBusy.value = false
    return
  }

  analysisBusy.value = true
  try {
    const result = await client.analyzeSql(props.sql)
    if (source !== sourceVersion || version !== analysisVersion || props.sql.trim() !== text) return
    sqlReferences.value = updateSqlTableReferences(sqlReferences.value, result)
    analysisState.value = result.status
    analysisMessage.value = result.message || (result.status !== 'valid' ? 'SQL 尚未完整，暂时保留上次识别结果' : '')
    if (result.status === 'valid') {
      if (sqlAnalysisCache.size >= MAX_SQL_ANALYSIS_CACHE) {
        const oldestKey = sqlAnalysisCache.keys().next().value
        if (oldestKey) sqlAnalysisCache.delete(oldestKey)
      }
      sqlAnalysisCache.set(text, result)
    }
  } catch (error) {
    if (source !== sourceVersion || version !== analysisVersion) return
    analysisState.value = 'invalid'
    analysisMessage.value = `${errorMessage(error)}；保留上次识别结果`
  } finally { if (source === sourceVersion && version === analysisVersion) analysisBusy.value = false }
}

watch([active, () => props.datasourceId, () => props.datasourceSchema, () => props.sql], ([mounted, datasourceId], previous) => {
  clearTimeout(sqlTimer)
  analysisVersion++
  client.cancelAnalysis()
  if (previous && (datasourceId !== previous[1] || props.datasourceSchema !== previous[2])) {
    sourceVersion++
    client.dispose(); client = createTableMetadataClient()
    sqlAnalysisCache.clear()
    clearStructureCooldowns()
    clearGlobalRefreshCooldown()
    clearCatalogRefreshCooldown()
    quickBusy.value = false
    quickLimitNotice.value = ''
    sqlReferences.value = []; structures.value = {}; detailErrors.value = {}; detailBusy.value = {}; expanded.value = []; fieldSearch.value = {}
    analysisMessage.value = ''; analysisState.value = 'valid'; analysisBusy.value = false
    closePicker()
  }
  if (!mounted || !datasourceId) return
  if (!props.sql.trim()) { sqlReferences.value = []; analysisMessage.value = ''; analysisBusy.value = false; return }
  analysisBusy.value = true
  const version = analysisVersion
  sqlTimer = setTimeout(() => { void analyzeSql(version) }, 600)
})

async function loadStructure(table: TableSelection, refresh = false) {
  const datasourceId = props.datasourceId
  if (!datasourceId) return
  const key = tableKey(table)
  const version = sourceVersion
  if (detailBusy.value[key]) return

  if (refresh) {
    if (isStructureCoolingDown(key)) return
    setStructureCooldown(key, 5000)
  }

  detailBusy.value = { ...detailBusy.value, [key]: true }
  detailErrors.value = { ...detailErrors.value, [key]: '' }
  try {
    const result = await client.getStructure(datasourceId, { schema: table.schema || '', name: table.name }, refresh)
    if (version !== sourceVersion || datasourceId !== props.datasourceId) return
    structures.value = { ...structures.value, [key]: result, [tableKey(result)]: result }
    detailErrors.value = { ...detailErrors.value, [key]: '' }
  } catch (error) {
    if (version === sourceVersion && datasourceId === props.datasourceId) {
      const msg = errorMessage(error)
      detailErrors.value = { ...detailErrors.value, [key]: msg }
      if (/COOLDOWN/i.test(msg)) {
        const retryAfter = (error as any)?.details?.retryAfterSeconds
        setStructureCooldown(key, (typeof retryAfter === 'number' && retryAfter > 0 ? retryAfter : 5) * 1000)
      }
    }
  } finally {
    if (version === sourceVersion && datasourceId === props.datasourceId) {
      detailBusy.value = { ...detailBusy.value, [key]: false }
    }
  }
}

async function toggleTable(row: ContextTable) {
  const key = rowKey(row)
  if (isExpanded(row)) {
    expanded.value = expanded.value.filter(item => item !== key && !row.requestKeys.includes(item)); return
  }
  expanded.value = [...expanded.value, key]
  const hasStructure = Boolean(structures.value[key] || row.structure)
  const hasError = Boolean(rowError(row))
  if (!hasStructure && !hasError) {
    await loadStructure(row)
  }
}

function removeManual(row: ContextTable) {
  emit('update:modelValue', props.modelValue.filter(table => !row.requestKeys.includes(tableKey(table)) && tableKey(table) !== rowKey(row)))
}

async function refreshMetadata() {
  if (!props.datasourceId || analysisBusy.value || rows.value.some(isBusy) || isGlobalCoolingDown.value) return
  setGlobalRefreshCooldown(5000)

  clearTimeout(sqlTimer)
  void analyzeSql()
  await Promise.all(rows.value.filter(isExpanded).map(row => loadStructure(row, true)))
}

const pickerOpen = ref(false)
const pickerElement = ref<HTMLElement | null>(null)
const pickerSearchInput = ref<HTMLInputElement | null>(null)
const catalogSearch = ref('')
const catalogSchema = ref('')
let appliedSearch = ''
let appliedSchema = ''
const catalog = ref<CatalogTable[]>([])
const catalogHasMore = ref(false)
const catalogBusy = ref(false)
const catalogError = ref('')
const hasSearched = ref(false)
const draftSelection = ref<TableSelection[]>([])
let returnFocus: HTMLElement | null = null
const isSelected = (table: TableSelection) => draftSelection.value.some(item => tableKey(item) === tableKey(table))

const directAddCandidate = computed(() => {
  const term = catalogSearch.value.trim()
  if (!term) return null
  const parsed = parseTableName(term, catalogSchema.value.trim())
  if (!parsed) return null
  const alreadySelected = isSelected(parsed)
  return { ...parsed, alreadySelected }
})

function addDirectTable() {
  if (!directAddCandidate.value || directAddCandidate.value.alreadySelected) return
  if (draftSelection.value.length >= selectionLimit) return
  const { schema, name } = directAddCandidate.value
  draftSelection.value = [...draftSelection.value, { schema, name }]
}

async function loadCatalog(append = false, refresh = false) {
  if (!pickerOpen.value || !props.datasourceId) return
  if (catalogBusy.value && append) return
  const datasourceId = props.datasourceId
  const source = sourceVersion
  const version = ++catalogVersion
  catalogBusy.value = true; catalogError.value = ''
  if (!append) { catalog.value = []; catalogHasMore.value = false }
  try {
    const result = await client.listTables(datasourceId, { schema: catalogSchema.value.trim(), search: catalogSearch.value.trim(), offset: append ? catalog.value.length : 0, refresh })
    if (source !== sourceVersion || version !== catalogVersion || !pickerOpen.value) return
    const combined = append ? [...catalog.value, ...result.tables] : result.tables
    catalog.value = [...new Map(combined.map(table => [tableKey(table), table])).values()]
    catalogHasMore.value = result.hasMore
  } catch (error) {
    if (source === sourceVersion && version === catalogVersion && pickerOpen.value) catalogError.value = errorMessage(error)
  } finally { if (source === sourceVersion && version === catalogVersion) catalogBusy.value = false }
}

function onSearchTrigger(refresh = false) {
  if (!pickerOpen.value || !props.datasourceId) return
  if (catalogBusy.value) return
  if (refresh) {
    if (isCatalogCoolingDown.value) return
    setCatalogRefreshCooldown(5000)
  }
  appliedSearch = catalogSearch.value
  appliedSchema = catalogSchema.value
  catalogFilterChanged.value = false
  hasSearched.value = true
  void loadCatalog(false, refresh)
}

function loadAllCatalog() {
  catalogSearch.value = ''
  appliedSearch = ''
  appliedSchema = catalogSchema.value
  onSearchTrigger(false)
}

async function openPicker() {
  if (!props.datasourceId) return
  returnFocus = typeof document === 'undefined' ? null : document.activeElement as HTMLElement | null
  draftSelection.value = props.modelValue.map(table => ({ ...table }))
  catalogSearch.value = ''; catalogSchema.value = ''; catalog.value = []; catalogError.value = ''
  appliedSearch = ''; appliedSchema = ''
  hasSearched.value = false
  catalogFilterChanged.value = false
  pickerOpen.value = true
  await nextTick(); pickerSearchInput.value?.focus()
}

function closePicker() {
  pickerOpen.value = false
  catalogVersion++
  catalogBusy.value = false
  catalogFilterChanged.value = false
  client.cancelCatalog(props.datasourceId ?? undefined)
  returnFocus?.focus(); returnFocus = null
}

function toggleSelection(table: TableSelection) {
  if (!isSelected(table) && draftSelection.value.length >= selectionLimit) return
  draftSelection.value = isSelected(table) ? draftSelection.value.filter(item => tableKey(item) !== tableKey(table)) : [...draftSelection.value, { schema: table.schema, name: table.name }]
}

async function confirmSelection() {
  if (draftSelection.value.length > selectionLimit) return
  const selected = draftSelection.value.map(table => ({ schema: table.schema, name: table.name }))
  emit('update:modelValue', selected)
  closePicker()
}

watch([catalogSearch, catalogSchema], ([search, schema]) => {
  if (!pickerOpen.value) return
  if (search === appliedSearch && schema === appliedSchema) return
  catalogVersion++
  client.cancelCatalog(props.datasourceId ?? undefined)
  catalogBusy.value = false
  catalogError.value = ''
  catalog.value = []
  catalogHasMore.value = false
  catalogFilterChanged.value = true
})

function handlePickerKey(event: KeyboardEvent) {
  if (event.key === 'Escape') { event.preventDefault(); closePicker(); return }
  if (event.key !== 'Tab') return
  const controls = pickerElement.value?.querySelectorAll<HTMLElement>('button:not([disabled]), input:not([disabled]), [tabindex="0"]')
  if (!controls?.length) return
  const first = controls[0], last = controls[controls.length - 1]
  if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus() }
  else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus() }
}

onMounted(() => { active.value = true })
onBeforeUnmount(() => {
  active.value = false; sourceVersion++; analysisVersion++; catalogVersion++
  clearTimeout(sqlTimer)
  clearStructureCooldowns()
  clearGlobalRefreshCooldown()
  clearCatalogRefreshCooldown()
  quickBusy.value = false
  client.dispose(); returnFocus?.focus()
})
</script>

<template>
  <section v-bind="$attrs" class="table-context-panel" aria-label="SQL 数据表上下文">
    <div class="context-header">
      <strong><Database :size="14" /> 数据表 <span class="table-count">{{ rows.length }}</span></strong>
      <div class="context-actions">
        <button type="button" class="context-icon-btn" :disabled="!datasourceId || analysisBusy || rows.some(isBusy) || isGlobalCoolingDown" aria-label="刷新表结构和 SQL 识别" :title="isGlobalCoolingDown ? `${globalCooldownRemaining}秒后可刷新（冷却中）` : '刷新表结构和 SQL 识别'" @click="refreshMetadata"><RefreshCw :size="13" /></button>
        <button type="button" class="context-button" :disabled="!datasourceId" @click="openPicker"><Plus :size="12" /> 选择表</button>
      </div>
    </div>

    <!-- Quick Manual Table Input -->
    <div v-if="datasourceId" class="context-quick-bar">
      <input
        v-model="quickInputTable"
        placeholder="输入表名直接获取结构（如 bfm_staff）"
        class="quick-input"
        aria-label="人工输入表名获取结构"
        @keydown.enter.prevent="addQuickTable"
      />
      <button
        type="button"
        class="quick-add-btn"
        :disabled="!quickInputTable.trim() || quickBusy"
        title="人工输入表名，直接获取真实表结构"
        @click="addQuickTable"
      >
        <Loader2 v-if="quickBusy" :size="11" class="spin" />
        <span v-else>获取结构</span>
      </button>
    </div>
    <p v-if="quickLimitNotice" class="context-notice warning" role="status">{{ quickLimitNotice }}</p>

    <div v-if="datasourceId" class="context-summary"><span>手动选择 {{ manualCount }}</span><span>SQL 引用 {{ sqlCount }}</span><span v-if="analysisBusy" class="identifying"><Loader2 :size="11" class="spin" /> 识别中</span><span v-else class="static-hint" title="仅识别 SQL 引用，不访问业务库">仅识别 SQL 引用，不访问业务库</span></div>
    <p v-if="analysisMessage" class="context-notice" :class="{ warning: analysisState !== 'valid' }" role="status">{{ analysisMessage }}</p>
    <div v-if="!datasourceId" class="context-empty"><Database :size="24" /><strong>请先选择数据源</strong><span>选择数据源后，可输入表名获取结构或在目录中选择</span></div>
    <div v-else-if="!rows.length" class="context-empty"><Database :size="24" /><strong>{{ analysisBusy ? '正在识别 SQL 涉及的表' : '还没有数据表' }}</strong><span>在上方直接输入表名获取结构，或选择表目录</span><button type="button" class="context-button" @click="openPicker"><Plus :size="12" /> 选择表</button></div>
    <div v-else class="context-table-list">
      <article v-for="row in rows" :key="rowKey(row)" class="context-table" :class="{ expanded: isExpanded(row) }">
        <div class="table-card-heading">
          <button type="button" class="table-expander" :aria-expanded="isExpanded(row)" @click="toggleTable(row)">
            <ChevronDown v-if="isExpanded(row)" :size="13" /><ChevronRight v-else :size="13" />
            <span class="table-identity"><span class="table-schema">{{ row.schema || '按数据源搜索路径解析' }}</span><strong>{{ row.name }}</strong></span>
          </button>
          <button v-if="row.manual" type="button" class="context-icon-btn remove-table" :aria-label="`取消手动选择 ${row.name}`" title="取消手动选择；SQL 仍引用时保留" @click="removeManual(row)"><X :size="12" /></button>
        </div>
        <div class="table-tags"><span v-if="row.manual" class="source-tag manual">手动选择</span><span v-if="row.sql" class="source-tag">SQL 引用</span><span v-if="row.aliases.length" class="table-alias">别名 {{ row.aliases.join('、') }}</span></div>
        <p v-if="row.structure?.comment" class="table-comment">{{ row.structure.comment }}</p>
        <div v-if="isExpanded(row)" class="table-details">
          <p v-if="isBusy(row)" class="detail-status" role="status"><Loader2 :size="12" class="spin" /> 正在读取真实表结构…</p>
          <div v-if="rowError(row)" class="detail-error" role="status"><span>{{ row.structure ? `更新失败：${rowError(row)}（保留上次结果，获取时间：${formatFetchedAt(row.structure.fetchedAt)}）` : rowError(row) }}</span><button type="button" class="context-text-btn" :disabled="isBusy(row) || isStructureCoolingDown(rowKey(row))" :title="isStructureCoolingDown(rowKey(row)) ? `${getStructureCooldownRemaining(rowKey(row))}秒后可刷新（冷却中）` : '重试'" @click="loadStructure(row, true)">{{ isStructureCoolingDown(rowKey(row)) ? '冷却中' : '重试' }}</button></div>
          <template v-if="row.structure">
            <div class="column-tools"><span>{{ row.structure.columns.length }} 个字段<small v-if="row.structure.fetchedAt" class="fetched-time" :title="row.structure.fetchedAt"> · 上次获取时间: {{ formatFetchedAt(row.structure.fetchedAt) }}</small></span><button type="button" class="context-text-btn" :disabled="isBusy(row) || isStructureCoolingDown(rowKey(row))" :title="isStructureCoolingDown(rowKey(row)) ? `${getStructureCooldownRemaining(rowKey(row))}秒后可刷新（冷却中）` : '刷新'" @click="loadStructure(row, true)">{{ isStructureCoolingDown(rowKey(row)) ? '冷却中' : '刷新' }}</button></div>
            <label class="field-search"><Search :size="12" /><input v-model="fieldSearch[rowKey(row)]" :aria-label="`搜索 ${row.name} 的字段`" placeholder="搜索字段名 / 注释" /></label>
            <div class="column-list">
              <div v-for="column in visibleColumns(row)" :key="column.name" class="column-row">
                <div class="column-name"><strong>{{ column.name }}</strong><KeyRound v-if="column.primaryKey" :size="11" class="primary-key" aria-label="主键" /><span v-if="column.unique" class="constraint-tag">唯一</span></div>
                <div class="column-type"><code>{{ column.type }}</code><span>{{ column.nullable ? '可空' : '非空' }}</span></div>
                <p v-if="column.comment" class="column-comment">{{ column.comment }}</p>
                <p v-if="column.defaultValue != null" class="column-default">默认值 <code>{{ column.defaultValue }}</code></p>
              </div>
              <p v-if="!visibleColumns(row).length" class="detail-status">{{ row.structure.columns.length ? '没有匹配的字段' : '暂无读取字段' }}</p>
            </div>
            <div v-if="row.structure.foreignKeys.length" class="foreign-keys"><strong><Link2 :size="12" /> 数据库外键</strong><p v-for="fk in row.structure.foreignKeys" :key="fk.name"><span>{{ fk.columns.join(', ') }}</span><span>→ {{ fk.referencedSchema }}.{{ fk.referencedTable }} ({{ fk.referencedColumns.join(', ') }})</span></p></div>
            <p v-if="row.roles.length" class="reference-roles">SQL 用途：{{ row.roles.map(roleLabel).join('、') }}</p>
          </template>
          <div v-else-if="!isBusy(row) && !rowError(row)" class="detail-status">
            <button type="button" class="context-text-btn" :disabled="isBusy(row) || isStructureCoolingDown(rowKey(row))" :title="isStructureCoolingDown(rowKey(row)) ? `${getStructureCooldownRemaining(rowKey(row))}秒后可刷新（冷却中）` : '获取结构'" @click="loadStructure(row, true)">{{ isStructureCoolingDown(rowKey(row)) ? '冷却中' : '获取结构' }}</button>
          </div>
        </div>
      </article>
    </div>
    <p class="context-footer" title="不执行业务 SQL">SQL 识别不连库 · 表结构按需读取</p>
  </section>

  <Teleport to="body">
    <div v-if="pickerOpen" class="table-picker-overlay" @click.self="closePicker">
      <div ref="pickerElement" class="table-picker" role="dialog" aria-modal="true" aria-labelledby="table-picker-title" @keydown="handlePickerKey">
        <div class="picker-header"><div><h2 id="table-picker-title"><Database :size="17" /> 选择数据表</h2><p>人工输入表名查询或直接添加，避免全量扫库</p></div><button type="button" class="context-icon-btn" aria-label="关闭选表" @click="closePicker"><X :size="17" /></button></div>
        <div class="picker-filters">
          <div class="picker-filter-group search-group">
            <label for="picker-table-search" class="filter-label">表名</label>
            <div class="picker-search">
              <Search :size="14" />
              <input
                id="picker-table-search"
                ref="pickerSearchInput"
                v-model="catalogSearch"
                placeholder="输入表名或注释（如 bfm_staff）"
                aria-label="输入表名或表注释"
                @keydown.enter.prevent="onSearchTrigger(false)"
              />
            </div>
          </div>
          <div class="picker-filter-group schema-group">
            <label for="picker-schema-filter" class="filter-label">Schema</label>
            <input
              id="picker-schema-filter"
              v-model="catalogSchema"
              class="schema-filter"
              placeholder="全部"
              aria-label="按 Schema 筛选"
              @keydown.enter.prevent="onSearchTrigger(false)"
            />
          </div>
          <div class="picker-filter-actions">
            <button
              type="button"
              class="context-button primary-action-btn search-action-btn"
              :disabled="catalogBusy"
              title="执行精确/模糊查询"
              @click="onSearchTrigger(false)"
            >
              <Search :size="12" /> 查询
            </button>
            <button
              type="button"
              class="context-icon-btn"
              :disabled="catalogBusy || isCatalogCoolingDown"
              aria-label="刷新查询"
              :title="isCatalogCoolingDown ? `${catalogCooldownRemaining}秒后可刷新（冷却中）` : '刷新'"
              @click="onSearchTrigger(true)"
            >
              <RefreshCw :size="14" />
            </button>
          </div>
        </div>

        <!-- Direct Table Identification & Quick Add Bar -->
        <div v-if="directAddCandidate" class="picker-direct-bar">
          <span class="direct-table-label">识别表名：<code>{{ directAddCandidate.schema ? directAddCandidate.schema + '.' : '' }}{{ directAddCandidate.name }}</code></span>
          <button
            v-if="!directAddCandidate.alreadySelected"
            type="button"
            class="direct-add-action-btn"
            @click="addDirectTable"
          >
            <Plus :size="11" /> 直接添加此表
          </button>
          <span v-else class="direct-added-tag">✓ 已加入已选列表</span>
        </div>

        <div v-if="draftSelection.length" class="picker-selected"><span>已选 {{ draftSelection.length }}</span><button v-for="table in draftSelection" :key="tableKey(table)" type="button" @click="toggleSelection(table)" :aria-label="`取消选择 ${table.schema}.${table.name}`">{{ table.schema ? table.schema + '.' : '' }}{{ table.name }} <X :size="10" /></button></div>
        <p v-if="draftSelection.length >= selectionLimit" class="selection-limit-notice" role="status">最多选择 {{ selectionLimit }} 张表，取消部分选择后可继续添加。</p>

        <div class="picker-catalog" :aria-busy="catalogBusy">
          <div v-if="catalogError" class="picker-status error" role="status"><span>{{ catalogError }}</span><button type="button" class="context-button" @click="onSearchTrigger(true)">重新加载</button></div>
          <div v-else-if="catalogFilterChanged" class="picker-status filter-changed" role="status">
            <Search :size="20" class="guide-icon" />
            <strong>筛选条件已改变，请点击查询</strong>
            <p>输入表名或 Schema 后，点击「查询」按钮获取目录</p>
            <button type="button" class="context-button primary guide-btn" :disabled="catalogBusy" @click="onSearchTrigger(false)">
              <Search :size="12" /> 立即查询
            </button>
          </div>
          <template v-else-if="!hasSearched && !catalog.length && !catalogBusy">
            <div class="picker-status initial-guide">
              <Search :size="26" class="guide-icon" />
              <strong>人工输入表名查询，或直接添加表</strong>
              <p>在上方输入表名后点击「查询」获取表目录，避免全量扫库。</p>
              <button type="button" class="context-button secondary guide-btn" @click="loadAllCatalog">
                查看全部表目录
              </button>
            </div>
          </template>
          <template v-else>
            <div class="catalog-head"><span>数据表 / 注释</span><span>Schema</span></div>
            <label
              v-for="table in catalog"
              :key="tableKey(table)"
              class="catalog-row"
              :class="{ selected: isSelected(table), 'at-selection-limit': !isSelected(table) && draftSelection.length >= selectionLimit }"
            >
              <input
                type="checkbox"
                class="catalog-checkbox"
                :checked="isSelected(table)"
                :disabled="!isSelected(table) && draftSelection.length >= selectionLimit"
                @change="toggleSelection(table)"
              />
              <span class="catalog-info">
                <strong>{{ table.name }}</strong>
                <span>{{ table.comment || '暂无表注释' }}</span>
              </span>
              <span class="catalog-schema">
                {{ table.schema }}
                <small v-if="table.kind && table.kind !== 'table'">{{ table.kind === 'view' ? '视图' : table.kind === 'materialized_view' ? '物化视图' : '外部表' }}</small>
              </span>
            </label>
            <div v-if="catalogBusy" class="picker-status" role="status"><Loader2 :size="18" class="spin" /> 正在读取表目录…</div>
            <div v-else-if="!catalog.length" class="picker-status empty-catalog">
              <p>没有匹配的表，或当前账号无权读取</p>
              <button
                v-if="directAddCandidate && !directAddCandidate.alreadySelected"
                type="button"
                class="context-button primary direct-btn-large"
                @click="addDirectTable"
              >
                直接添加「{{ directAddCandidate.name }}」并获取结构
              </button>
            </div>
            <button v-else-if="catalogHasMore" type="button" class="load-more" :disabled="catalogBusy" @click="loadCatalog(true)">{{ catalogBusy ? '正在加载…' : '加载更多' }}</button>
          </template>
        </div>
        <div class="picker-footer"><span>已选择 {{ draftSelection.length }} / {{ selectionLimit }} 张表</span><div><button type="button" class="context-button secondary" @click="closePicker">取消</button><button type="button" class="context-button primary" :disabled="draftSelection.length > selectionLimit" @click="confirmSelection">确认选择</button></div></div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.table-context-panel { width: 300px; min-width: 240px; max-width: 100%; height: 100%; min-height: 0; flex-shrink: 0; display: flex; flex-direction: column; background: #fff; color: #334155; font-size: 12px; overflow: hidden; border: 1px solid #e3eaf5; border-radius: 7px; box-sizing: border-box; }
.context-header { display: flex; align-items: center; justify-content: space-between; gap: 5px; padding: 10px; border-bottom: 1px solid #edf1f7; flex-shrink: 0; }
.context-header strong, .context-actions, .context-button, .context-icon-btn, .identifying, .foreign-keys > strong { display: inline-flex; align-items: center; gap: 5px; }
.context-header strong { color: #334c70; white-space: nowrap; }
.table-count { padding: 0 5px; background: #edf3ff; color: #2463df; border-radius: 4px; font-weight: 500; }
.context-actions { gap: 4px; }
.context-button, .context-icon-btn, .context-text-btn { cursor: pointer; font: inherit; background: #fff; border: 1px solid #dce6fa; border-radius: 5px; color: #316be4; }
.context-button { padding: 4px 7px; white-space: nowrap; justify-content: center; }
.context-icon-btn { border-color: transparent; padding: 4px; justify-content: center; flex-shrink: 0; }
.context-button:hover, .context-icon-btn:hover { background: #f0f5ff; }
button:disabled { opacity: .45; cursor: not-allowed; }
button:focus-visible, input:focus-visible { outline: 2px solid #5687f5; outline-offset: 2px; }

/* Direct Quick Add Bar on Main Panel */
.context-quick-bar { display: flex; align-items: center; gap: 4px; padding: 8px 10px; border-bottom: 1px solid #edf1f7; background: #f8fafc; }
.quick-input { flex: 1; min-width: 0; height: 26px; padding: 0 7px; border: 1px solid #dce4f0; border-radius: 4px; font-size: 11px; color: #334155; background: #ffffff; }
.quick-input:focus { outline: none; border-color: #3977f6; box-shadow: 0 0 0 2px rgba(57, 119, 246, 0.12); }
.quick-add-btn { height: 26px; padding: 0 8px; border: 1px solid #3977f6; border-radius: 4px; background: #3977f6; color: #ffffff; font-size: 11px; font-weight: 500; cursor: pointer; white-space: nowrap; display: inline-flex; align-items: center; gap: 3px; }
.quick-add-btn:hover:not(:disabled) { background: #2563eb; border-color: #2563eb; }
.quick-add-btn:disabled { opacity: .5; cursor: not-allowed; }

.context-summary { display: flex; flex-wrap: wrap; align-items: center; gap: 9px; padding: 8px 10px; color: #8796ad; font-size: 10px; }
.static-hint, .identifying { margin-left: auto; color: #6685ae; }
.context-notice { font-size: 11px; line-height: 1.6; margin: 0 8px 8px; padding: 6px 8px; background: #f2f6ff; border-radius: 5px; overflow-wrap: anywhere; }
.context-notice.warning { color: #946318; background: #fff8e9; }
.context-empty { flex: 1; display: flex; align-items: center; justify-content: center; flex-direction: column; gap: 10px; padding: 25px 12px; text-align: center; color: #98a5ba; font-size: 11px; min-height: 120px; }
.context-empty strong { font-size: 12px; color: #677a95; }
.context-table-list { flex: 1; min-height: 0; overflow: auto; padding: 0 7px 9px; }
.context-table { margin-bottom: 7px; border: 1px solid #e5ebf4; border-radius: 6px; overflow: hidden; }
.context-table.expanded { border-color: #ccdcfc; }
.table-card-heading { display: flex; align-items: flex-start; padding: 8px 6px 3px; gap: 2px; }
.table-expander { flex: 1; min-width: 0; display: flex; align-items: center; gap: 5px; text-align: left; background: none; border: 0; padding: 0; cursor: pointer; font: inherit; color: #8090a8; }
.table-expander > svg { flex-shrink: 0; }
.table-identity { display: flex; flex-direction: column; gap: 3px; min-width: 0; overflow-wrap: anywhere; }
.table-schema { font-size: 10px; color: #98a5b8; }
.table-identity strong { color: #334b70; font-size: 11px; font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-weight: 600; }
.remove-table { color: #94a3b8; }
.table-tags { padding: 4px 9px 8px 24px; display: flex; gap: 5px; flex-wrap: wrap; align-items: center; }
.source-tag { font-size: 9px; border-radius: 3px; color: #4871be; background: #edf3ff; padding: 2px 4px; white-space: nowrap; }
.source-tag.manual { color: #308376; background: #eaf8f2; }
.table-alias { font-size: 10px; color: #94a3b8; overflow-wrap: anywhere; }
.table-comment { color: #7c8ca4; font-size: 10px; margin: -2px 9px 8px 24px; line-height: 1.5; overflow-wrap: anywhere; }
.table-details { border-top: 1px solid #eaf0f8; padding: 7px 8px; background: #fafcff; }
.detail-status { margin: 9px 0; display: flex; align-items: center; gap: 5px; color: #91a0b5; font-size: 10px; }
.detail-error { color: #b35435; font-size: 11px; line-height: 1.6; display: flex; flex-direction: column; align-items: flex-start; padding: 4px 0; overflow-wrap: anywhere; }
.context-text-btn { border: 0; background: transparent; padding: 1px 0; font-size: 10px; }
.column-tools { display: flex; justify-content: space-between; font-size: 10px; color: #8a9ab1; align-items: center; margin-bottom: 7px; }
.field-search { display: flex; align-items: center; gap: 5px; border: 1px solid #e3eaf4; border-radius: 4px; background: #fff; color: #9aabc3; padding: 4px 5px; }
.field-search input { min-width: 0; width: 100%; border: 0; font: inherit; font-size: 10px; color: #52647d; outline: none; background: transparent; }
.column-row { padding: 9px 1px 7px; border-bottom: 1px solid #edf1f6; overflow-wrap: anywhere; }
.column-row:last-child { border-bottom: 0; }
.column-name { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; font-size: 10.5px; color: #405674; }
.column-name strong { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-weight: 500; }
.primary-key { color: #c59227; }
.constraint-tag { color: #a286b8; font-size: 9px; border: 1px solid #e8def0; border-radius: 2px; padding: 0 2px; }
.column-type { display: flex; justify-content: space-between; gap: 6px; color: #94a1b4; margin-top: 4px; font-size: 9px; }
.column-type code { color: #6885ad; font-size: 10px; }
.column-type span { flex-shrink: 0; }
.column-comment, .column-default { font-size: 10px; color: #8c9bb0; line-height: 1.6; margin: 3px 0 0; }
.column-default code { font-size: 9px; }
.foreign-keys { border-top: 1px solid #e6edf7; padding-top: 9px; margin-top: 4px; font-size: 10px; color: #7186a5; }
.foreign-keys > strong { font-size: 10px; font-weight: 500; }
.foreign-keys p { display: flex; flex-direction: column; gap: 3px; font-family: ui-monospace, monospace; font-size: 9px; line-height: 1.5; overflow-wrap: anywhere; }
.reference-roles { font-size: 9px; color: #99a6ba; margin: 8px 0 1px; }
.context-footer { margin: auto 0 0; padding: 8px; border-top: 1px solid #edf1f7; color: #a0aec3; text-align: center; font-size: 10px; flex-shrink: 0; }
.spin { animation: context-spin 1s linear infinite; }
@keyframes context-spin { to { transform: rotate(360deg); } }

/* Table Picker Modal */
.table-picker-overlay { position: fixed; inset: 0; z-index: 2200; background: rgba(15, 30, 52, .35); display: flex; justify-content: center; align-items: center; padding: 20px; color: #334155; font-family: inherit; font-size: 12px; }
.table-picker { width: 680px; max-width: 100%; max-height: min(730px, calc(100vh - 48px)); display: flex; flex-direction: column; border-radius: 10px; background: #fff; box-shadow: 0 18px 65px rgba(15, 36, 70, .22); overflow: hidden; }
.picker-header { display: flex; justify-content: space-between; align-items: flex-start; padding: 19px 20px 15px; border-bottom: 1px solid #edf1f7; gap: 12px; }
.picker-header h2 { display: flex; align-items: center; gap: 7px; font-size: 15px; margin: 0 0 7px; color: #334b70; }
.picker-header h2 svg { color: #3977f6; }
.picker-filters { display: flex; gap: 10px; align-items: center; padding: 14px 20px 10px; }
.picker-filter-group { display: flex; align-items: center; gap: 6px; min-width: 0; }
.filter-label { font-size: 11px; font-weight: 600; color: #475569; white-space: nowrap; flex-shrink: 0; }
.search-group { flex: 1 1 auto; min-width: 160px; }
.picker-search { flex: 1 1 auto; min-width: 0; display: flex; align-items: center; gap: 7px; padding: 6px 9px; border: 1px solid #dae4f3; border-radius: 5px; color: #9babbe; background: #fff; box-sizing: border-box; }
.picker-filters .picker-search input { width: 100%; min-width: 0; border: 0 !important; background: transparent; font: inherit; color: #4b607e; outline: 0; box-shadow: none !important; padding: 0; font-size: 12px; }
.schema-group { flex: 0 0 145px; width: 145px; max-width: 160px; min-width: 100px; }
.picker-filters input.schema-filter, .schema-group input.schema-filter { flex: 1 1 0; width: 100% !important; min-width: 0; font: inherit; color: #4b607e; padding: 6px 9px; border: 1px solid #dae4f3; border-radius: 5px; font-size: 12px; background: #fff; box-sizing: border-box; }
.picker-filter-actions { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }
.search-action-btn { padding: 6px 12px; background: #3977f6; color: #fff; border-color: #3977f6; font-size: 12px; font-weight: 500; display: inline-flex; align-items: center; gap: 4px; }
.search-action-btn:hover:not(:disabled) { background: #2563eb; }

/* Direct Table Candidate Hint */
.picker-direct-bar { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 6px 12px; margin: 0 20px 10px; background: #eff6ff; border: 1px solid #bfdbfe; border-radius: 5px; font-size: 11px; color: #1e40af; }
.direct-table-label code { background: #dbeafe; padding: 1px 5px; border-radius: 3px; font-weight: 600; color: #1d4ed8; font-family: ui-monospace, monospace; }
.direct-add-action-btn { display: inline-flex; align-items: center; gap: 4px; padding: 3px 8px; background: #1d4ed8; color: #ffffff; border: 0; border-radius: 4px; font-size: 11px; font-weight: 500; cursor: pointer; }
.direct-add-action-btn:hover { background: #1e40af; }
.direct-added-tag { color: #16a34a; font-weight: 500; }

.picker-selected { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; padding: 0 20px 10px; max-height: 100px; overflow: auto; }
.picker-selected > span { color: #8a9ab2; font-size: 10px; margin-right: 3px; }
.picker-selected button { display: inline-flex; align-items: center; gap: 5px; background: #eef4ff; border: 1px solid #e0eaff; border-radius: 4px; color: #5480ce; font-size: 10px; padding: 3px 5px; cursor: pointer; max-width: 100%; overflow-wrap: anywhere; text-align: left; }
.picker-catalog { margin: 0 20px 15px; min-height: 200px; max-height: 420px; overflow-y: auto; border: 1px solid #e6ecf6; border-radius: 6px; background: #fff; }
.catalog-head { display: flex; justify-content: space-between; background: #f7f9fd; border-bottom: 1px solid #e6ecf6; color: #7c8da7; padding: 9px 14px 9px 40px; font-size: 11px; font-weight: 500; position: sticky; top: 0; z-index: 2; }
.catalog-row { display: flex; gap: 12px; align-items: center; padding: 10px 14px; border-bottom: 1px solid #eff3f8; cursor: pointer; transition: background-color 0.12s ease; }
.catalog-row:last-child { border-bottom: none; }
.catalog-row:hover { background: #f7faff; }
.catalog-row.selected { background: #eff6ff; }
.catalog-row.at-selection-limit { opacity: .55; cursor: not-allowed; }
.selection-limit-notice { margin: 0 20px 10px; padding: 6px 9px; background: #fff8e9; border-radius: 4px; color: #946318; font-size: 11px; line-height: 1.5; }
.catalog-checkbox,
.catalog-row input[type="checkbox"],
.catalog-row input {
  width: 15px !important;
  height: 15px !important;
  min-width: 15px !important;
  max-width: 15px !important;
  margin: 0 !important;
  padding: 0 !important;
  border: 1px solid #cbd5e1 !important;
  border-radius: 3px !important;
  background: #fff !important;
  flex: 0 0 15px !important;
  flex-shrink: 0 !important;
  box-shadow: none !important;
  outline: none !important;
  cursor: pointer;
  accent-color: #2563eb;
}
.catalog-info { display: flex; flex-direction: column; gap: 3px; min-width: 0; flex: 1; }
.catalog-info strong { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; font-weight: 600; color: #334b70; overflow-wrap: anywhere; }
.catalog-row.selected .catalog-info strong { color: #1d4ed8; }
.catalog-info > span { color: #8c9bb0; font-size: 11px; line-height: 1.4; overflow-wrap: anywhere; }
.catalog-schema { display: flex; flex-direction: column; align-items: flex-end; gap: 3px; color: #8d9ab0; font-size: 11px; flex-shrink: 0; }
.catalog-schema small { font-size: 9.5px; color: #2563eb; background: #e0edff; padding: 1px 4px; border-radius: 3px; font-weight: 500; }
.picker-status { display: flex; align-items: center; justify-content: center; gap: 8px; padding: 50px 20px; color: #99a6ba; font-size: 12px; text-align: center; }
.picker-status.error { flex-direction: column; color: #b06b4d; }
.picker-status.initial-guide { flex-direction: column; gap: 8px; color: #64748b; padding: 45px 20px; }
.initial-guide .guide-icon { color: #94a3b8; }
.initial-guide strong { font-size: 13px; color: #334155; }
.initial-guide p { margin: 0; font-size: 11px; color: #94a3b8; }
.guide-btn { margin-top: 6px; }
.empty-catalog { flex-direction: column; gap: 10px; }
.direct-btn-large { padding: 6px 14px; }
.load-more { display: block; width: 100%; padding: 10px; border: 0; background: #fff; color: #3676e8; font: inherit; font-size: 11px; cursor: pointer; }
.picker-footer { border-top: 1px solid #edf1f7; display: flex; align-items: center; justify-content: space-between; padding: 13px 20px; gap: 10px; }
.picker-footer > span { color: #94a3b8; font-size: 11px; }
.picker-footer > div { display: flex; gap: 8px; }
.picker-footer .context-button { padding: 6px 16px; }
.context-button.primary { color: #fff; background: #1b66ec; border-color: #1b66ec; }
.context-button.primary:hover { background: #0052d9; }

/* -------------------------------------------------------------
   SQL Agent Collapsible Table Management Pane Layout Override
   Only applies when mounted with id="sql-agent-table-context"
   ------------------------------------------------------------- */
#sql-agent-table-context.table-context-panel {
  width: 100%;
  min-width: 0;
  max-width: 100%;
  height: auto;
  min-height: 0;
  border: none;
  border-radius: 0;
  background: transparent;
  overflow: visible;
}

#sql-agent-table-context .context-header {
  padding: 8px 12px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

#sql-agent-table-context .context-quick-bar {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  background: #ffffff;
  margin-top: 6px;
  max-width: 480px;
}

#sql-agent-table-context .context-summary {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 6px;
  margin-top: 4px;
}

#sql-agent-table-context .context-empty {
  flex: none;
  min-height: 0;
  padding: 10px 14px;
  flex-direction: row;
  align-items: center;
  justify-content: flex-start;
  gap: 12px;
  text-align: left;
  background: #f8fafc;
  border: 1px dashed #cbd5e1;
  border-radius: 6px;
  margin: 6px 0;
}

#sql-agent-table-context .context-empty strong {
  font-size: 12px;
  color: #334155;
  white-space: nowrap;
}

#sql-agent-table-context .context-empty span {
  font-size: 11px;
  color: #64748b;
}

#sql-agent-table-context .context-empty .context-button {
  margin-left: auto;
  flex-shrink: 0;
}

#sql-agent-table-context .context-table-list {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 8px;
  padding: 6px 0;
  max-height: 220px;
  overflow-y: auto;
  overflow-x: hidden;
}

#sql-agent-table-context .context-table {
  margin-bottom: 0;
  display: flex;
  flex-direction: column;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

#sql-agent-table-context .context-table:hover {
  border-color: #cbd5e1;
}

#sql-agent-table-context .context-table.expanded {
  grid-column: 1 / -1;
  border-color: #93c5fd;
  box-shadow: 0 2px 8px rgba(37, 99, 235, 0.08);
}

#sql-agent-table-context .table-details {
  max-height: 160px;
  overflow-y: auto;
  padding: 8px 10px;
  background: #f8fafc;
}

#sql-agent-table-context .column-list {
  max-height: 120px;
  overflow-y: auto;
}

#sql-agent-table-context .context-footer {
  margin: 4px 0 0;
  padding: 2px 4px;
  border-top: none;
  text-align: right;
  font-size: 10px;
  color: #94a3b8;
}

@media (max-width: 650px) {
  .picker-filters { flex-wrap: wrap; gap: 8px; padding: 12px; }
  .search-group { flex: 1 1 100%; width: 100%; }
  .schema-group { flex: 1 1 auto; width: auto; max-width: none; }
  .picker-filter-actions { flex: 0 0 auto; }
  .picker-catalog { margin: 0 12px 12px; }
  .picker-header, .picker-footer { padding: 13px; }

  #sql-agent-table-context .context-header {
    flex-direction: column;
    align-items: stretch;
    gap: 8px;
  }
  #sql-agent-table-context .context-actions {
    justify-content: flex-end;
  }
  #sql-agent-table-context .context-quick-bar {
    max-width: 100%;
  }
  #sql-agent-table-context .context-empty {
    flex-direction: column;
    text-align: center;
    justify-content: center;
    gap: 6px;
  }
  #sql-agent-table-context .context-empty .context-button {
    margin-left: 0;
  }
  #sql-agent-table-context .context-table-list {
    grid-template-columns: 1fr;
  }
}
</style>
