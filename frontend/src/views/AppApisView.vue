<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  Plus, Database, ArrowLeft, CheckCircle2, XCircle, Clock,
  AlertCircle, Search, Layers, FileCode2, ArrowRight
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

const route = useRoute()
const router = useRouter()
const app = ref<App | null>(null)
const rows = ref<EndpointSummary[]>([])
const loading = ref(true)
const error = ref('')
const search = ref('')
const filterStatus = ref<'all' | 'published' | 'draft'>('all')
const filterMethod = ref<string>('all')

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
  error.value = ''
  loading.value = true
  const appId = String(route.params.appId || '')
  try {
    app.value = await api.getApp(appId)
    const list = await api.listEndpoints(appId)
    rows.value = Array.isArray(list) ? list : []
  } catch (err) {
    app.value = null
    error.value = err instanceof Error ? err.message : '加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(reload)
watch(() => route.params.appId, reload)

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
          <button class="btn line" @click="router.push(`/apps/${app.id}/sql-assets`)">
            <Database :size="14" /> SQL 资产库
          </button>
          <button class="btn btn-primary" @click="router.push(`/apps/${app.id}/endpoints/new`)">
            <Plus :size="15" /> 新建接口
          </button>
        </div>
      </header>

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
                  <button class="row-enter-btn" title="进入编辑配置" @click.stop="openRow(row)">
                    <span>编辑</span>
                    <ArrowRight :size="12" class="btn-arrow" />
                  </button>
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
</style>
