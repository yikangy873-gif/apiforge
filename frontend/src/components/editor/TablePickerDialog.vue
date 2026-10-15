<script setup lang="ts">
import { computed, ref, watch, nextTick, onBeforeUnmount } from 'vue'
import { Database, Search, X, RefreshCw, Loader2, Plus, Check } from 'lucide-vue-next'
import { createTableMetadataClient } from '../../api/tableMetadata'
import { tableKey, type CatalogTable, type TableSelection } from '../../tableContext'

const props = defineProps<{
  open: boolean
  datasourceId: string | null
  datasourceSchema?: string
  modelValue: TableSelection[]
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'confirm', tables: TableSelection[]): void
  (e: 'update:modelValue', tables: TableSelection[]): void
}>()

let client = createTableMetadataClient()
let catalogVersion = 0
const selectionLimit = 100

const dialogRef = ref<HTMLElement | null>(null)
const searchInputRef = ref<HTMLInputElement | null>(null)

const draftSelection = ref<TableSelection[]>([])
const catalogSearch = ref('')
const catalogSchema = ref('')
let appliedSearch = ''
let appliedSchema = ''
const catalog = ref<CatalogTable[]>([])
const catalogHasMore = ref(false)
const catalogBusy = ref(false)
const catalogError = ref('')
const hasSearched = ref(false)
const catalogFilterChanged = ref(false)

// Cooldown timer for refresh button (5s)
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

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : '读取失败，请稍后重试'
}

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

const isSelected = (table: TableSelection) =>
  draftSelection.value.some(item => tableKey(item) === tableKey(table))

const directAddCandidate = computed(() => {
  const term = catalogSearch.value.trim()
  if (!term) return null
  const parsed = parseTableName(term, catalogSchema.value.trim() || props.datasourceSchema)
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

function toggleSelection(table: TableSelection) {
  if (!isSelected(table)) {
    if (draftSelection.value.length >= selectionLimit) return
    draftSelection.value = [...draftSelection.value, { schema: table.schema, name: table.name }]
  } else {
    draftSelection.value = draftSelection.value.filter(item => tableKey(item) !== tableKey(table))
  }
}

function removeSelection(table: TableSelection) {
  draftSelection.value = draftSelection.value.filter(item => tableKey(item) !== tableKey(table))
}

async function loadCatalog(append = false, refresh = false) {
  if (!props.open || !props.datasourceId) return
  if (catalogBusy.value && append) return
  const datasourceId = props.datasourceId
  const version = ++catalogVersion
  catalogBusy.value = true
  catalogError.value = ''
  if (!append) {
    catalog.value = []
    catalogHasMore.value = false
  }
  try {
    const result = await client.listTables(datasourceId, {
      schema: catalogSchema.value.trim(),
      search: catalogSearch.value.trim(),
      offset: append ? catalog.value.length : 0,
      refresh
    })
    if (version !== catalogVersion || !props.open) return
    const combined = append ? [...catalog.value, ...result.tables] : result.tables
    catalog.value = [...new Map(combined.map(table => [tableKey(table), table])).values()]
    catalogHasMore.value = result.hasMore
  } catch (error) {
    if (version === catalogVersion && props.open) {
      catalogError.value = errorMessage(error)
    }
  } finally {
    if (version === catalogVersion) {
      catalogBusy.value = false
    }
  }
}

function onSearchTrigger(refresh = false) {
  if (!props.open || !props.datasourceId) return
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

watch([catalogSearch, catalogSchema], ([search, schema]) => {
  if (!props.open) return
  if (search === appliedSearch && schema === appliedSchema) return
  catalogVersion++
  client.cancelCatalog(props.datasourceId ?? undefined)
  catalogBusy.value = false
  catalogError.value = ''
  catalog.value = []
  catalogHasMore.value = false
  catalogFilterChanged.value = true
})

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) {
      draftSelection.value = (props.modelValue || []).map(t => ({ ...t }))
      catalogSearch.value = ''
      catalogSchema.value = props.datasourceSchema || ''
      appliedSearch = ''
      appliedSchema = ''
      catalog.value = []
      catalogError.value = ''
      hasSearched.value = false
      catalogFilterChanged.value = false
      nextTick(() => {
        searchInputRef.value?.focus()
      })
    } else {
      catalogVersion++
      catalogBusy.value = false
      catalogFilterChanged.value = false
      client.cancelCatalog(props.datasourceId ?? undefined)
    }
  },
  { immediate: true }
)

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') {
    event.preventDefault()
    emit('close')
    return
  }
  if (event.key === 'Tab' && dialogRef.value) {
    const controls = dialogRef.value.querySelectorAll<HTMLElement>(
      'button:not([disabled]), input:not([disabled]), [tabindex="0"]'
    )
    if (!controls.length) return
    const first = controls[0]
    const last = controls[controls.length - 1]
    if (event.shiftKey && document.activeElement === first) {
      event.preventDefault()
      last.focus()
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault()
      first.focus()
    }
  }
}

function confirmSelection() {
  if (draftSelection.value.length > selectionLimit) return
  const selected = draftSelection.value.map(t => ({ schema: t.schema, name: t.name }))
  emit('update:modelValue', selected)
  emit('confirm', selected)
}

onBeforeUnmount(() => {
  catalogVersion++
  clearCatalogRefreshCooldown()
  client.dispose()
})
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="table-picker-overlay"
      @click.self="emit('close')"
    >
      <div
        ref="dialogRef"
        class="table-picker"
        role="dialog"
        aria-modal="true"
        aria-labelledby="table-picker-title"
        @keydown="handleKeydown"
      >
        <!-- Modal Header -->
        <div class="picker-header">
          <div class="header-text">
            <h2 id="table-picker-title" class="picker-title">
              <Database :size="18" class="picker-header-icon" />
              <span>添加数据表</span>
            </h2>
            <p class="picker-subtitle">
              搜索并勾选需要使用的数据表，确认后将添加至对话上下文
            </p>
          </div>
          <button
            type="button"
            class="picker-close-btn"
            aria-label="关闭选表弹窗"
            @click="emit('close')"
          >
            <X :size="16" />
          </button>
        </div>

        <!-- Warning if no datasource -->
        <div v-if="!datasourceId" class="picker-no-ds-banner">
          请先在编辑区选择有效的数据源后再添加数据表。
        </div>

        <!-- Search & Filter Controls -->
        <div v-else class="picker-filters">
          <div class="picker-filter-group search-group">
            <label for="picker-table-search" class="filter-label">表名 / 注释</label>
            <div class="picker-search">
              <Search :size="14" class="search-icon" />
              <input
                id="picker-table-search"
                ref="searchInputRef"
                v-model="catalogSearch"
                placeholder="输入表名或注释（如 bfm_staff）"
                aria-label="输入表名或注释"
                @keydown.enter.prevent="onSearchTrigger(false)"
              />
              <button
                v-if="catalogSearch"
                type="button"
                class="clear-search-btn"
                title="清空搜索"
                @click="catalogSearch = ''"
              >
                <X :size="12" />
              </button>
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
              class="search-action-btn"
              :disabled="catalogBusy"
              title="按条件搜索数据表"
              @click="onSearchTrigger(false)"
            >
              <Search :size="13" />
              <span>查询</span>
            </button>
            <button
              type="button"
              class="refresh-action-btn"
              :disabled="catalogBusy || isCatalogCoolingDown"
              :title="isCatalogCoolingDown ? `${catalogCooldownRemaining}秒后可刷新` : '刷新查询'"
              aria-label="刷新查询"
              @click="onSearchTrigger(true)"
            >
              <RefreshCw :size="14" :class="{ spin: catalogBusy }" />
            </button>
          </div>
        </div>

        <!-- Direct Candidate Quick Add Bar -->
        <div v-if="directAddCandidate" class="picker-direct-bar">
          <span class="direct-table-label">
            识别表名：<code>{{ directAddCandidate.schema ? directAddCandidate.schema + '.' : '' }}{{ directAddCandidate.name }}</code>
          </span>
          <button
            v-if="!directAddCandidate.alreadySelected"
            type="button"
            class="direct-add-action-btn"
            @click="addDirectTable"
          >
            <Plus :size="12" />
            <span>直接添加此表</span>
          </button>
          <span v-else class="direct-added-tag">
            <Check :size="13" /> 已在添加列表中
          </span>
        </div>

        <!-- Selected Tables Bar inside Dialog -->
        <div v-if="draftSelection.length" class="picker-selected">
          <span class="selected-label">已勾选 {{ draftSelection.length }} 张表：</span>
          <div class="selected-tags-scroll">
            <span
              v-for="table in draftSelection"
              :key="tableKey(table)"
              class="picker-selected-tag"
            >
              <span>{{ table.schema ? `${table.schema}.${table.name}` : table.name }}</span>
              <button
                type="button"
                class="btn-tag-remove"
                :aria-label="`取消选择 ${table.name}`"
                @click="removeSelection(table)"
              >
                <X :size="11" />
              </button>
            </span>
          </div>
        </div>

        <p v-if="draftSelection.length >= selectionLimit" class="selection-limit-notice" role="status">
          最多选择 {{ selectionLimit }} 张表，已达到上限。
        </p>

        <!-- Catalog / Search Results Area -->
        <div class="picker-catalog" :aria-busy="catalogBusy">
          <!-- Error State -->
          <div v-if="catalogError" class="picker-status error" role="status">
            <span>{{ catalogError }}</span>
            <button type="button" class="status-btn" @click="onSearchTrigger(true)">
              重新加载
            </button>
          </div>

          <!-- Filter Changed Hint -->
          <div v-else-if="catalogFilterChanged" class="picker-status filter-changed" role="status">
            <Search :size="20" class="guide-icon" />
            <strong>筛选条件已改变，请点击查询</strong>
            <p>输入表名或 Schema 后，点击「查询」按钮获取表目录</p>
            <button
              type="button"
              class="primary-guide-btn"
              :disabled="catalogBusy"
              @click="onSearchTrigger(false)"
            >
              <Search :size="12" /> 立即查询
            </button>
          </div>

          <!-- Initial Guide State -->
          <template v-else-if="!hasSearched && !catalog.length && !catalogBusy">
            <div class="picker-status initial-guide">
              <Search :size="28" class="guide-icon" />
              <strong>搜索或输入表名获取数据表</strong>
              <p>在上方输入表名并点击「查询」，避免全量扫库；也可直接查看全部表目录。</p>
              <button
                type="button"
                class="secondary-guide-btn"
                @click="loadAllCatalog"
              >
                查看全部表目录
              </button>
            </div>
          </template>

          <!-- Search Results Table -->
          <template v-else>
            <div class="catalog-head">
              <span class="head-table-info">数据表 / 注释</span>
              <span class="head-schema-info">Schema / 类型</span>
            </div>

            <div class="catalog-rows-container">
              <label
                v-for="table in catalog"
                :key="tableKey(table)"
                class="catalog-row"
                :class="{
                  selected: isSelected(table),
                  'at-selection-limit': !isSelected(table) && draftSelection.length >= selectionLimit
                }"
              >
                <input
                  type="checkbox"
                  class="catalog-checkbox"
                  :checked="isSelected(table)"
                  :disabled="!isSelected(table) && draftSelection.length >= selectionLimit"
                  @change="toggleSelection(table)"
                />
                <div class="catalog-info">
                  <span class="table-name-text">{{ table.name }}</span>
                  <span class="table-comment-text">{{ table.comment || '暂无表注释' }}</span>
                </div>
                <div class="catalog-schema-kind">
                  <span class="schema-badge">{{ table.schema }}</span>
                  <span v-if="table.kind && table.kind !== 'table'" class="kind-badge">
                    {{ table.kind === 'view' ? '视图' : table.kind === 'materialized_view' ? '物化视图' : '外部表' }}
                  </span>
                </div>
              </label>

              <!-- Loading Indicator -->
              <div v-if="catalogBusy" class="picker-status loading" role="status">
                <Loader2 :size="18" class="spin" />
                <span>正在读取表目录…</span>
              </div>

              <!-- Empty State -->
              <div v-else-if="!catalog.length" class="picker-status empty-catalog">
                <p>未找到匹配的数据表，或当前数据库账号无读取权限</p>
                <button
                  v-if="directAddCandidate && !directAddCandidate.alreadySelected"
                  type="button"
                  class="direct-add-large-btn"
                  @click="addDirectTable"
                >
                  直接添加「{{ directAddCandidate.name }}」至列表
                </button>
              </div>

              <!-- Load More Button -->
              <div v-else-if="catalogHasMore" class="load-more-wrapper">
                <button
                  type="button"
                  class="load-more-btn"
                  :disabled="catalogBusy"
                  @click="loadCatalog(true)"
                >
                  {{ catalogBusy ? '正在加载…' : '加载更多数据表' }}
                </button>
              </div>
            </div>
          </template>
        </div>

        <!-- Footer Actions -->
        <div class="picker-footer">
          <div class="footer-count">
            已选择 <strong>{{ draftSelection.length }}</strong> / {{ selectionLimit }} 张表
          </div>
          <div class="footer-buttons">
            <button
              type="button"
              class="btn-cancel"
              @click="emit('close')"
            >
              取消
            </button>
            <button
              type="button"
              class="btn-confirm"
              :disabled="draftSelection.length > selectionLimit"
              @click="confirmSelection"
            >
              确认添加
            </button>
          </div>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.table-picker-overlay {
  position: fixed;
  inset: 0;
  z-index: 2200;
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(2px);
  display: flex;
  justify-content: center;
  align-items: center;
  padding: 20px;
  color: #334155;
  font-family: inherit;
  font-size: 12px;
}

.table-picker {
  background: #ffffff;
  width: 680px;
  max-width: 95vw;
  max-height: 85vh;
  border-radius: 12px;
  box-shadow: 0 20px 25px -5px rgba(0, 0, 0, 0.1), 0 8px 10px -6px rgba(0, 0, 0, 0.1);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border: 1px solid #e2e8f0;
}

.picker-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  padding: 18px 24px 14px;
  border-bottom: 1px solid #f1f5f9;
  background: #ffffff;
}

.picker-header-icon {
  color: #2563eb;
  flex-shrink: 0;
}

.picker-title {
  margin: 0;
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 16px;
  font-weight: 600;
  color: #0f172a;
}

.picker-subtitle {
  margin: 4px 0 0 0;
  font-size: 12.5px;
  color: #64748b;
}

.picker-close-btn {
  background: transparent;
  border: none;
  padding: 4px;
  border-radius: 6px;
  color: #94a3b8;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all 0.15s;
}

.picker-close-btn:hover {
  color: #334155;
  background: #f1f5f9;
}

.picker-no-ds-banner {
  margin: 20px 24px;
  padding: 12px 16px;
  background: #fef2f2;
  border: 1px solid #fecaca;
  color: #dc2626;
  border-radius: 6px;
  font-size: 13px;
}

.picker-filters {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  padding: 14px 24px;
  background: #f8fafc;
  border-bottom: 1px solid #edf2f7;
}

.picker-filter-group {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}

.search-group {
  flex: 1 1 auto;
  min-width: 200px;
}

.schema-group {
  flex: 0 0 130px;
}

.filter-label {
  font-size: 11.5px;
  font-weight: 600;
  color: #475569;
}

.picker-search {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
  transition: border-color 0.15s;
}

.picker-search:focus-within {
  border-color: #2563eb;
  box-shadow: 0 0 0 1px #2563eb;
}

.search-icon {
  color: #94a3b8;
  flex-shrink: 0;
}

.picker-search input {
  flex: 1;
  border: none !important;
  outline: none !important;
  background: transparent;
  font-size: 12.5px;
  color: #1e293b;
  padding: 0;
  box-shadow: none !important;
}

.clear-search-btn {
  background: transparent;
  border: none;
  padding: 2px;
  color: #94a3b8;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
}

.clear-search-btn:hover {
  color: #475569;
}

.schema-filter {
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
  padding: 6px 10px;
  font-size: 12.5px;
  color: #1e293b;
  outline: none;
  box-sizing: border-box;
  width: 100%;
}

.schema-filter:focus {
  border-color: #2563eb;
  box-shadow: 0 0 0 1px #2563eb;
}

.picker-filter-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  height: 33px;
}

.search-action-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  background: #2563eb;
  color: #ffffff;
  border: 1px solid #2563eb;
  border-radius: 6px;
  height: 33px;
  padding: 0 14px;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.15s;
}

.search-action-btn:hover:not(:disabled) {
  background: #1d4ed8;
}

.search-action-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.refresh-action-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 33px;
  height: 33px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
  color: #64748b;
  cursor: pointer;
  transition: all 0.15s;
}

.refresh-action-btn:hover:not(:disabled) {
  color: #1e293b;
  background: #f1f5f9;
  border-color: #94a3b8;
}

.refresh-action-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.picker-direct-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 7px 14px;
  margin: 10px 24px 0;
  background: #eff6ff;
  border: 1px solid #bfdbfe;
  border-radius: 6px;
  font-size: 11.5px;
  color: #1e40af;
}

.direct-table-label code {
  background: #dbeafe;
  padding: 1px 5px;
  border-radius: 3px;
  font-weight: 600;
  color: #1d4ed8;
  font-family: ui-monospace, monospace;
}

.direct-add-action-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 9px;
  background: #1d4ed8;
  color: #ffffff;
  border: none;
  border-radius: 4px;
  font-size: 11px;
  font-weight: 500;
  cursor: pointer;
}

.direct-add-action-btn:hover {
  background: #1e40af;
}

.direct-added-tag {
  color: #16a34a;
  font-weight: 500;
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

.picker-selected {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 24px 0;
  flex-wrap: wrap;
}

.selected-label {
  font-size: 11.5px;
  font-weight: 600;
  color: #475569;
  white-space: nowrap;
}

.selected-tags-scroll {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  max-height: 72px;
  overflow-y: auto;
}

.picker-selected-tag {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 7px;
  background: #e0e7ff;
  color: #3730a3;
  border-radius: 4px;
  font-size: 11.5px;
  font-family: ui-monospace, monospace;
}

.btn-tag-remove {
  background: transparent;
  border: none;
  padding: 0;
  color: #4338ca;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
}

.btn-tag-remove:hover {
  color: #dc2626;
}

.selection-limit-notice {
  margin: 8px 24px 0;
  padding: 6px 10px;
  background: #fff8e9;
  border: 1px solid #fde68a;
  border-radius: 4px;
  color: #92400e;
  font-size: 11.5px;
}

.picker-catalog {
  flex: 1;
  min-height: 220px;
  max-height: 360px;
  overflow-y: auto;
  margin: 10px 24px 14px;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  background: #ffffff;
  display: flex;
  flex-direction: column;
}

.catalog-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 16px 8px 44px;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
  font-size: 11.5px;
  font-weight: 600;
  color: #64748b;
  position: sticky;
  top: 0;
  z-index: 2;
}

.catalog-rows-container {
  display: flex;
  flex-direction: column;
  overflow-y: auto;
  flex: 1;
}

.catalog-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 10px 16px;
  border-bottom: 1px solid #f1f5f9;
  cursor: pointer;
  transition: background 0.12s;
}

.catalog-row:last-child {
  border-bottom: none;
}

.catalog-row:hover {
  background: #f8fafc;
}

.catalog-row.selected {
  background: #eff6ff;
}

.catalog-row.at-selection-limit {
  opacity: 0.55;
  cursor: not-allowed;
}

.catalog-checkbox {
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
  box-shadow: none !important;
  outline: none !important;
  accent-color: #2563eb;
  cursor: pointer;
}

.catalog-info {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.table-name-text {
  font-size: 12.5px;
  font-weight: 600;
  color: #1e293b;
  font-family: ui-monospace, monospace;
}

.table-comment-text {
  font-size: 11.5px;
  color: #64748b;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.catalog-schema-kind {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.schema-badge {
  background: #f1f5f9;
  color: #475569;
  padding: 2px 6px;
  border-radius: 4px;
  font-size: 11px;
  font-family: ui-monospace, monospace;
}

.kind-badge {
  background: #fef3c7;
  color: #92400e;
  padding: 1px 5px;
  border-radius: 3px;
  font-size: 10.5px;
  font-weight: 500;
}

.picker-status {
  padding: 30px 20px;
  text-align: center;
  color: #64748b;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
}

.picker-status.error {
  color: #dc2626;
  background: #fef2f2;
}

.status-btn {
  background: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  padding: 4px 10px;
  font-size: 11.5px;
  cursor: pointer;
  color: #1e293b;
}

.guide-icon {
  color: #3b82f6;
  opacity: 0.8;
}

.primary-guide-btn {
  margin-top: 4px;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 5px 12px;
  background: #2563eb;
  color: #ffffff;
  border: none;
  border-radius: 6px;
  font-size: 12px;
  cursor: pointer;
}

.secondary-guide-btn {
  margin-top: 4px;
  padding: 5px 12px;
  background: #f1f5f9;
  color: #334155;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  font-size: 12px;
  cursor: pointer;
}

.secondary-guide-btn:hover {
  background: #e2e8f0;
}

.direct-add-large-btn {
  margin-top: 6px;
  padding: 5px 14px;
  background: #2563eb;
  color: #ffffff;
  border: none;
  border-radius: 6px;
  font-size: 12px;
  cursor: pointer;
}

.load-more-wrapper {
  padding: 8px 16px;
  text-align: center;
}

.load-more-btn {
  width: 100%;
  padding: 6px;
  background: #f8fafc;
  border: 1px dashed #cbd5e1;
  border-radius: 6px;
  font-size: 12px;
  color: #475569;
  cursor: pointer;
}

.load-more-btn:hover:not(:disabled) {
  background: #f1f5f9;
  color: #1e293b;
}

.picker-footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 12px 24px;
  border-top: 1px solid #e2e8f0;
  background: #f8fafc;
}

.footer-count {
  font-size: 12.5px;
  color: #64748b;
}

.footer-count strong {
  color: #1e293b;
}

.footer-buttons {
  display: flex;
  align-items: center;
  gap: 10px;
}

.btn-cancel {
  padding: 6px 16px;
  background: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: #475569;
  cursor: pointer;
  transition: all 0.15s;
}

.btn-cancel:hover {
  background: #f1f5f9;
  color: #1e293b;
}

.btn-confirm {
  padding: 6px 20px;
  background: #2563eb;
  border: 1px solid #2563eb;
  border-radius: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: #ffffff;
  cursor: pointer;
  transition: background 0.15s;
}

.btn-confirm:hover:not(:disabled) {
  background: #1d4ed8;
}

.btn-confirm:disabled {
  opacity: 0.5;
  cursor: not-allowed;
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
</style>
