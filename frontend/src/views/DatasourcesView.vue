<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, onServerPrefetch, reactive, ref, watch } from 'vue'
import {
  Database, Plus, CheckCircle2, AlertTriangle, AlertCircle,
  X, RefreshCw, Trash2, ShieldCheck, Eye, EyeOff,
  Search, RotateCcw, Info, SlidersHorizontal, Layers
} from 'lucide-vue-next'
import * as api from '../api/client'
import UiPagination from '../components/UiPagination.vue'
import type { ConnectionProof, Datasource, DatasourceReference } from '../types'

const rows = ref<Datasource[]>([])
const loading = ref(true)
const loadError = ref('')
const search = ref('')
const filterStatus = ref<'all' | 'connected' | 'stale' | 'untested'>('all')
const currentPage = ref(1)
const pageSize = ref(10)

const open = ref(false)
const editingId = ref<string | null>(null)
const editingRowVersion = ref<number | undefined>(undefined)
let editingGeneration = 0
const error = ref('')
const testMessage = ref('')
const testOk = ref(false)
const proof = ref<ConnectionProof | null>(null)
const testedSnap = ref('')
const password = ref('')
const passwordDirty = ref(false)
const showPassword = ref(false)
const references = ref<DatasourceReference[]>([])
const confirmDelete = ref(false)
const saving = ref(false)
const testing = ref(false)
const deleting = ref(false)

const form = reactive({
  name: '',
  host: '',
  port: '' as string | number,
  database: '',
  schema: '',
  username: '',
  options: '',
})

const snap = computed(() => JSON.stringify({
  host: form.host.trim(),
  port: Number(form.port),
  database: form.database.trim(),
  schema: form.schema.trim(),
  username: form.username.trim(),
  options: form.options.trim(),
  passwordDirty: passwordDirty.value,
  password: password.value,
}))

function statusText(row: Datasource): string {
  if (row.status === 'connected') return '最近保存验证通过'
  if (row.status === 'stale') return '配置已修改待重测'
  return '尚未完成验证'
}

function statusBadgeClass(row: Datasource): string {
  if (row.status === 'connected') return 'connected'
  if (row.status === 'stale') return 'stale'
  return 'untested'
}

function statusTooltip(row: Datasource): string {
  if (row.status === 'connected') return '最近一次保存时连接测试通过，非后台心跳探活'
  if (row.status === 'stale') return '配置已变更，请重新测试连接并保存验证结果。'
  return '该数据源尚未执行连接测试验证'
}

async function reload() {
  loading.value = true
  loadError.value = ''
  try {
    rows.value = await api.listDatasources()
  } catch (err) {
    loadError.value = err instanceof Error ? err.message : '加载数据源列表失败'
  } finally {
    loading.value = false
  }
}

function handleKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape') {
    if (confirmDelete.value) {
      confirmDelete.value = false
      return
    }
    if (open.value) {
      open.value = false
    }
  }
}

onMounted(() => {
  window.addEventListener('keydown', handleKeydown)
  void reload()
})

onServerPrefetch(reload)

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeydown)
})

const connectedCount = computed(() => rows.value.filter(r => r.status === 'connected').length)
const staleCount = computed(() => rows.value.filter(r => r.status === 'stale').length)
const untestedCount = computed(() => rows.value.filter(r => r.status !== 'connected' && r.status !== 'stale').length)

const filteredRows = computed(() => {
  let list = rows.value
  const q = search.value.trim().toLowerCase()
  if (q) {
    list = list.filter(r =>
      (r.name && r.name.toLowerCase().includes(q)) ||
      (r.host && r.host.toLowerCase().includes(q)) ||
      (String(r.port).includes(q)) ||
      (r.database && r.database.toLowerCase().includes(q)) ||
      (r.schema && r.schema.toLowerCase().includes(q)) ||
      (r.username && r.username.toLowerCase().includes(q)) ||
      (r.references && r.references.some(ref =>
        (ref.appName && ref.appName.toLowerCase().includes(q)) ||
        (ref.endpointName && ref.endpointName.toLowerCase().includes(q))
      ))
    )
  }
  if (filterStatus.value === 'connected') {
    list = list.filter(r => r.status === 'connected')
  } else if (filterStatus.value === 'stale') {
    list = list.filter(r => r.status === 'stale')
  } else if (filterStatus.value === 'untested') {
    list = list.filter(r => r.status !== 'connected' && r.status !== 'stale')
  }
  return list
})


const totalPages = computed(() => Math.max(1, Math.ceil(filteredRows.value.length / pageSize.value)))

const pagedRows = computed(() => {
  const start = (currentPage.value - 1) * pageSize.value
  return filteredRows.value.slice(start, start + pageSize.value)
})

watch([search, filterStatus], () => {
  currentPage.value = 1
})

watch([filteredRows, pageSize], () => {
  if (currentPage.value > totalPages.value) {
    currentPage.value = totalPages.value
  }
})

function resetFilters() {
  search.value = ''
  filterStatus.value = 'all'
}

function blank() {
  editingGeneration++
  editingId.value = null
  editingRowVersion.value = undefined
  form.name = ''
  form.host = ''
  form.port = 5432
  form.database = ''
  form.schema = 'public'
  form.username = ''
  form.options = ''
  password.value = ''
  passwordDirty.value = false
  showPassword.value = false
  error.value = ''
  testMessage.value = ''
  testOk.value = false
  proof.value = null
  testedSnap.value = ''
  references.value = []
  confirmDelete.value = false
  open.value = true
}

async function edit(row: Datasource) {
  blank()
  editingId.value = row.id
  editingRowVersion.value = api.validRowVersion(row.rowVersion)
  form.name = row.name
  form.host = row.host
  form.port = row.port
  form.database = row.database
  form.schema = row.schema
  form.username = row.username
  form.options = row.options
  password.value = ''
  passwordDirty.value = false
  open.value = true
  references.value = row.references || []
}

function dropProof() {
  proof.value = null
  testOk.value = false
  testedSnap.value = ''
}

function onConnectionInput() {
  dropProof()
  if (!editingId.value) {
    testMessage.value = ''
    return
  }
  testOk.value = false
  testMessage.value = '正在编辑草稿，尚未保存。线上仍用已保存配置；保存并测试成功后才会按新连接生效。'
}

function onPasswordInput() {
  passwordDirty.value = true
  onConnectionInput()
}

async function test() {
  if (testing.value || saving.value || deleting.value) return
  error.value = ''
  testMessage.value = ''
  testOk.value = false
  proof.value = null
  testing.value = true
  try {
    const result = await api.testConnection({
      id: editingId.value ?? undefined,
      name: form.name.trim(),
      dbType: 'postgresql',
      host: form.host.trim(),
      port: Number(form.port),
      database: form.database.trim(),
      schema: form.schema.trim(),
      username: form.username.trim(),
      password: passwordDirty.value || !editingId.value ? password.value : undefined,
      options: form.options.trim(),
    })
    if (result.unreachable || !result.ok) {
      testMessage.value = result.reason
      return
    }
    proof.value = result.proof
    testedSnap.value = snap.value
    testOk.value = true
    testMessage.value = '连接测试成功（针对当前草稿）。保存后才会记成已连接并生效。'
  } finally {
    testing.value = false
  }
}

async function save() {
  if (saving.value || testing.value || deleting.value) return
  error.value = ''
  const targetGeneration = editingGeneration
  const targetId = editingId.value
  const port = Number(form.port)
  const body = {
    name: form.name.trim(),
    dbType: 'postgresql' as const,
    host: form.host.trim(),
    port,
    database: form.database.trim(),
    schema: form.schema.trim(),
    username: form.username.trim(),
    password: passwordDirty.value || !targetId ? password.value : '',
    options: form.options.trim(),
  }
  if (!body.name) {
    error.value = '请填写数据源名称'
    return
  }
  if (!targetId && !password.value) {
    error.value = '新建时要填写密码。密码保存后不会回显，也不会写入页面日志。'
    return
  }
  const canProve = Boolean(proof.value && testedSnap.value === snap.value)
  const targetProof = canProve ? proof.value ?? undefined : undefined
  const targetRowVersion = targetId ? api.validRowVersion(editingRowVersion.value) : undefined
  if (targetId && targetRowVersion === undefined) {
    error.value = '当前数据源缺少有效版本信息，请先复制本地输入后重新加载最新配置再保存。'
    return
  }
  saving.value = true
  try {
    if (targetId) {
      await api.updateDatasource(
        targetId,
        { ...body, rowVersion: targetRowVersion! },
        targetProof,
      )
    } else {
      await api.createDatasource(body, targetProof)
    }
    if (editingGeneration !== targetGeneration || editingId.value !== targetId) return
    open.value = false
    await reload()
  } catch (err) {
    if (editingGeneration !== targetGeneration || editingId.value !== targetId) return
    if (err instanceof api.ApiError && err.status === 409) {
      error.value = '配置已被他人更新，本地输入已保留，请先复制后重新打开最新配置'
      return
    }
    error.value = err instanceof Error ? err.message : '保存失败'
  } finally {
    saving.value = false
  }
}

async function askDelete() {
  if (!editingId.value) return
  references.value = await api.listDatasourceReferences(editingId.value)
  confirmDelete.value = true
}

async function remove() {
  if (!editingId.value || deleting.value) return
  deleting.value = true
  try {
    const result = await api.deleteDatasource(editingId.value, { force: references.value.length > 0 })
    if (!result.deleted) {
      references.value = result.references
      confirmDelete.value = true
      return
    }
    open.value = false
    confirmDelete.value = false
    await reload()
  } finally {
    deleting.value = false
  }
}

defineExpose({
  rows,
  loading,
  loadError,
  search,
  filterStatus,
  filteredRows,
  pagedRows,
  currentPage,
  pageSize,
  totalPages,
  connectedCount,
  staleCount,
  untestedCount,
  open,
  editingId,
  form,
  password,
  passwordDirty,
  showPassword,
  error,
  testMessage,
  testOk,
  confirmDelete,
  references,
  reload,
  blank,
  edit,
  test,
  save,
  askDelete,
  remove,
  resetFilters,
  onConnectionInput,
  onPasswordInput,
})
</script>

<template>
  <div class="datasources-page">
    <!-- Header -->
    <header class="page-hero">
      <div class="hero-left">
        <div class="hero-title-row">
          <div class="hero-badge-icon">
            <Database :size="20" />
          </div>
          <div>
            <h1>数据源管理</h1>
            <p class="hero-sub">统一配置与管理 PostgreSQL 数据库连接。状态反映最近保存时的连接验证结果；支持事务测试自动回滚与密码安全脱敏。</p>
          </div>
        </div>
      </div>

      <button class="btn btn-primary" type="button" @click="blank">
        <Plus :size="15" /> 新增数据源
      </button>
    </header>

    <!-- Stats row -->
    <div class="stats-overview-bar">
      <div class="stat-item">
        <span class="stat-label">数据源配置总数</span>
        <span class="stat-num">{{ rows.length }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">验证通过</span>
        <span class="stat-num color-green">{{ connectedCount }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">待重新验证</span>
        <span class="stat-num color-amber">{{ staleCount }}</span>
      </div>
      <template v-if="untestedCount > 0">
        <div class="stat-divider"></div>
        <div class="stat-item">
          <span class="stat-label">尚未验证</span>
          <span class="stat-num color-slate">{{ untestedCount }}</span>
        </div>
      </template>
      <div class="stat-divider"></div>
      <div class="stat-item stat-badges-group">
        <span class="stat-badge rollback" title="连接测试在独立事务中执行并自动回滚，不写入业务脏数据">
          <ShieldCheck :size="12" /> 事务自动回滚保护
        </span>
        <span class="stat-badge verify" title="状态反映最近一次保存或测试的连接验证结果，非后台心跳探活">
          <Info :size="12" /> 保存时验证结果
        </span>
      </div>
    </div>

    <!-- Filter & Search Toolbar -->
    <div class="ds-toolbar">
      <div class="status-tab-group">
        <button
          type="button"
          :class="['filter-tab', { active: filterStatus === 'all' }]"
          @click="filterStatus = 'all'"
        >
          全部数据源 <span class="tab-cnt">{{ rows.length }}</span>
        </button>
        <button
          type="button"
          :class="['filter-tab', { active: filterStatus === 'connected' }]"
          @click="filterStatus = 'connected'"
        >
          验证通过 <span class="tab-cnt green">{{ connectedCount }}</span>
        </button>
        <button
          type="button"
          :class="['filter-tab', { active: filterStatus === 'stale' }]"
          @click="filterStatus = 'stale'"
        >
          待重测 <span class="tab-cnt amber">{{ staleCount }}</span>
        </button>
        <button
          v-if="untestedCount > 0"
          type="button"
          :class="['filter-tab', { active: filterStatus === 'untested' }]"
          @click="filterStatus = 'untested'"
        >
          未验证 <span class="tab-cnt slate">{{ untestedCount }}</span>
        </button>
      </div>

      <div class="toolbar-right">
        <div class="search-input-wrap">
          <Search :size="14" class="search-ico" />
          <input
            v-model="search"
            type="search"
            placeholder="搜索数据源名称、主机、库名..."
            aria-label="搜索数据源"
          />
          <button
            v-if="search"
            type="button"
            class="search-clear-btn"
            title="清空搜索"
            @click="search = ''"
          >
            <X :size="12" />
          </button>
        </div>
      </div>
    </div>

    <!-- Active filter notification -->
    <div v-if="search.trim() || filterStatus !== 'all'" class="filter-match-bar">
      <span>
        筛选结果：显示 <strong>{{ filteredRows.length }}</strong> / 共 {{ rows.length }} 个数据源
        <span v-if="search.trim()">（包含 “{{ search.trim() }}”）</span>
      </span>
      <button type="button" class="reset-filter-link" @click="resetFilters">
        <RotateCcw :size="12" /> 重置筛选
      </button>
    </div>

    <!-- Datasources Table Card -->
    <section class="ds-container-card">
      <!-- Loading state -->
      <div v-if="loading" class="table-state-box table-loading">
        <RefreshCw :size="22" class="spin loading-spinner" />
        <p>正在加载数据源列表…</p>
      </div>

      <!-- Load error state -->
      <div v-else-if="loadError" class="table-state-box table-error-box">
        <AlertCircle :size="32" class="error-ico" />
        <h3>数据源列表加载失败</h3>
        <p class="error-msg">{{ loadError }}</p>
        <button type="button" class="btn btn-sm line" @click="reload">
          <RefreshCw :size="13" /> 重新加载
        </button>
      </div>

      <!-- Empty state: no data sources total -->
      <div v-else-if="rows.length === 0" class="table-state-box table-empty-box">
        <Database :size="40" class="empty-ico" />
        <h3>尚未添加任何数据库数据源</h3>
        <p>配置并验证 PostgreSQL 数据源后，可在接口工作台中编写 SQL 脚本并查询业务数据。</p>
        <button type="button" class="btn btn-primary" @click="blank">
          <Plus :size="14" /> 立即新增数据源
        </button>
      </div>

      <!-- Search empty state: no matching rows -->
      <div v-else-if="filteredRows.length === 0" class="table-state-box table-empty-box">
        <Search :size="36" class="empty-ico" />
        <h3>未找到符合条件的数据源</h3>
        <p>没有匹配搜索关键词或状态筛选的数据源配置。</p>
        <button type="button" class="btn btn-sm line" @click="resetFilters">
          <RotateCcw :size="13" /> 清空筛选条件
        </button>
      </div>

      <!-- Table View -->
      <div v-else class="table-content-area">
      <div class="table-scroll-wrap">
        <table class="modern-ds-table">
          <thead>
            <tr>
              <th style="min-width: 145px">数据源名称</th>
              <th style="width: 100px">数据库类型</th>
              <th style="min-width: 205px">连接地址与库</th>
              <th style="width: 160px">
                <span class="th-with-hint" title="反映最近一次保存时的连接验证结果，非后台心跳探活">
                  连接验证状态 <Info :size="11" />
                </span>
              </th>
              <th style="min-width: 175px">关联被引用接口</th>
              <th style="width: 90px; min-width: 90px; text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in pagedRows"
              :key="row.id"
              class="ds-table-row"
              title="点击编辑此数据源配置"
              @click="edit(row)"
            >
              <td>
                <div class="ds-name-cell">
                  <div class="ds-name-row">
                    <Database :size="15" class="ds-ico" />
                    <strong class="ds-name-text">{{ row.name }}</strong>
                  </div>
                  <div class="ds-sub-meta">
                    <span class="ds-user-text" :title="`连接账号: ${row.username}`">账号: {{ row.username }}</span>
                  </div>
                </div>
              </td>
              <td>
                <span class="pg-badge">PostgreSQL</span>
              </td>
              <td>
                <div class="conn-split-cell">
                  <div class="conn-line conn-net">
                    <span class="meta-label">主机:</span>
                    <code class="addr-mono">{{ row.host }}:{{ row.port }}</code>
                  </div>
                  <div class="conn-line conn-db">
                    <span class="meta-label">库名:</span>
                    <span class="db-name-val">{{ row.database }}</span>
                    <span class="schema-tag" :title="`模式 (Schema): ${row.schema || 'public'}`">
                      模式: {{ row.schema || 'public' }}
                    </span>
                  </div>
                </div>
              </td>
              <td>
                <div class="ds-status-cell">
                  <span
                    :class="['ds-status-pill', statusBadgeClass(row)]"
                    :title="statusTooltip(row)"
                  >
                    <span class="dot-indicator"></span>
                    <span>{{ statusText(row) }}</span>
                  </span>
                  <span class="status-sub-hint">保存时验证结果</span>
                </div>
              </td>
              <td>
                <div v-if="row.references && row.references.length" class="ref-summary-wrap">
                  <div class="ref-summary-header">
                    <span class="ref-count-badge">
                      <Layers :size="11" />
                      <span>共 {{ row.references.length }} 个接口引用</span>
                    </span>
                  </div>
                  <div class="ref-capsules-list">
                    <span
                      v-for="(refItem, idx) in row.references.slice(0, 2)"
                      :key="idx"
                      class="ref-capsule"
                      :title="`${refItem.appName} / ${refItem.endpointName} (${refItem.path})`"
                    >
                      <span class="ref-app-name">{{ refItem.appName }}</span>
                      <span class="ref-divider">/</span>
                      <span class="ref-ep-name">{{ refItem.endpointName }}</span>
                    </span>
                    <span
                      v-if="row.references.length > 2"
                      class="ref-capsule ref-more"
                      :title="row.references.slice(2).map(r => `${r.appName} / ${r.endpointName} (${r.path})`).join('\n')"
                    >
                      +{{ row.references.length - 2 }} 更多
                    </span>
                  </div>
                </div>
                <span v-else class="ref-empty">暂无接口引用</span>
              </td>
              <td style="text-align: right; white-space: nowrap">
                <button
                  type="button"
                  class="row-edit-btn"
                  title="编辑数据源配置与凭证"
                  @click.stop="edit(row)"
                >
                  <SlidersHorizontal :size="12" />
                  <span>配置</span>
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <UiPagination
        v-model:page="currentPage"
        v-model:pageSize="pageSize"
        :total="filteredRows.length"
      />
      </div>
    </section>

    <!-- Create / Edit Modal Dialog -->
    <div v-if="open" class="modal-shade" @click.self="open = false">
      <section
        class="modal-dialog ds-edit-dialog"
        role="dialog"
        aria-modal="true"
        :aria-label="editingId ? '编辑数据源' : '新增数据源'"
      >
        <div class="dialog-header">
          <div class="dialog-title-group">
            <Database :size="18" class="dialog-ico" />
            <div>
              <h3>{{ editingId ? '编辑数据源配置' : '新增 PostgreSQL 数据源' }}</h3>
              <p class="dialog-desc">配置数据库连接参数，密码保存后脱敏加密不回显，保护业务安全</p>
            </div>
          </div>
          <button type="button" class="dialog-close-btn" aria-label="关闭" @click="open = false">
            <X :size="16" />
          </button>
        </div>

        <div class="dialog-body ds-dialog-body">
          <!-- Database Type Banner -->
          <div class="form-section-box">
            <span class="section-title">数据库类型</span>
            <div class="db-type-selector">
              <button type="button" class="db-chip active">
                <span class="db-dot"></span>
                <strong>PostgreSQL</strong>
                <span class="chip-sub">已适配 · 支持事务回滚</span>
              </button>
              <button type="button" class="db-chip disabled" disabled title="规划中">
                <span>MySQL</span>
                <span class="chip-sub">规划中</span>
              </button>
              <button type="button" class="db-chip disabled" disabled title="规划中">
                <span>Oracle</span>
                <span class="chip-sub">规划中</span>
              </button>
              <button type="button" class="db-chip disabled" disabled title="规划中">
                <span>SQL Server</span>
                <span class="chip-sub">规划中</span>
              </button>
            </div>
          </div>

          <!-- Basic Info -->
          <div class="form-section-box">
            <span class="section-title">连接网络信息</span>
            <div class="form-field-group">
              <label class="form-label">
                <span>数据源名称 <b class="req">*</b></span>
                <input v-model="form.name" placeholder="例如：核心业务数据库、CRM 数据源" />
              </label>
            </div>

            <div class="grid-3-cols">
              <label class="form-label">
                <span>主机地址 (Host) <b class="req">*</b></span>
                <input v-model="form.host" placeholder="192.168.1.10" @input="onConnectionInput" />
              </label>
              <label class="form-label">
                <span>端口 (Port) <b class="req">*</b></span>
                <input v-model="form.port" type="number" placeholder="5432" @input="onConnectionInput" />
              </label>
              <label class="form-label">
                <span>数据库 (DB Name) <b class="req">*</b></span>
                <input v-model="form.database" placeholder="demo_db" @input="onConnectionInput" />
              </label>
            </div>
          </div>

          <!-- Schema & Advanced Options -->
          <div class="form-section-box">
            <span class="section-title">模式与高级连接选项</span>
            <div class="grid-2-cols">
              <label class="form-label">
                <span>模式 (Schema)</span>
                <input v-model="form.schema" placeholder="public" @input="onConnectionInput" />
              </label>
              <label class="form-label">
                <span>高级选项 (Options)</span>
                <input v-model="form.options" placeholder="例如：sslmode=require&connect_timeout=10" @input="onConnectionInput" />
              </label>
            </div>
          </div>

          <!-- Authentication Info -->
          <div class="form-section-box">
            <span class="section-title">账号认证信息</span>
            <div class="grid-2-cols">
              <label class="form-label">
                <span>用户名 <b class="req">*</b></span>
                <input v-model="form.username" placeholder="postgres / readonly_user" autocomplete="off" @input="onConnectionInput" />
              </label>
              <label class="form-label">
                <span>密码 <b v-if="!editingId" class="req">*</b></span>
                <div class="password-input-box">
                  <input
                    v-model="password"
                    :type="showPassword ? 'text' : 'password'"
                    autocomplete="new-password"
                    :placeholder="editingId ? '已保存密码不回显，留空表示不修改' : '输入数据库连接密码'"
                    @input="onPasswordInput"
                  />
                  <button type="button" class="pwd-toggle-btn" :title="showPassword ? '隐藏密码' : '显示密码'" @click="showPassword = !showPassword">
                    <EyeOff v-if="showPassword" :size="14" />
                    <Eye v-else :size="14" />
                  </button>
                </div>
              </label>
            </div>
            <p class="field-hint">密码用于执行 SQL 测试与正式调用，保存后服务端脱敏存储，界面绝不回显或打印日志。</p>
          </div>

          <!-- Test Result Feedback -->
          <div v-if="testMessage" :class="['test-feedback-box', testOk ? 'ok' : 'bad']">
            <CheckCircle2 v-if="testOk" :size="16" class="feedback-ico ok" />
            <AlertCircle v-else :size="16" class="feedback-ico bad" />
            <div class="feedback-text">{{ testMessage }}</div>
          </div>

          <!-- Error Feedback -->
          <p v-if="error" class="badbox">{{ error }}</p>

          <!-- Deletion with References Warning Modal -->
          <div v-if="confirmDelete" class="del-confirm-box">
            <div class="del-confirm-header">
              <AlertTriangle :size="18" class="warn-ico" />
              <strong>确认删除数据源？</strong>
            </div>
            <p v-if="references.length" class="del-warning-desc">
              下列 <strong>{{ references.length }}</strong> 个接口当前正在引用该数据源，删除后接口将失去数据源连接并无法调用：
              <span class="dep-items">
                {{ references.map((item) => `${item.appName} / ${item.endpointName}`).join('、') }}
              </span>
            </p>
            <p v-else class="del-warning-desc">
              此操作将彻底删除此数据源配置。
            </p>
            <div class="del-actions">
              <button type="button" class="btn ghost btn-sm" @click="confirmDelete = false">取消</button>
              <button type="button" class="btn danger btn-sm" :disabled="deleting" @click="remove">
                {{ deleting ? '删除中…' : references.length ? '强行删除' : '确认删除' }}
              </button>
            </div>
          </div>
        </div>

        <div class="dialog-footer ds-dialog-footer">
          <div>
            <button
              v-if="editingId && !confirmDelete"
              type="button"
              class="btn danger btn-sm"
              :disabled="saving || testing || deleting"
              @click="askDelete"
            >
              <Trash2 :size="13" /> 删除
            </button>
          </div>

          <div class="footer-right-buttons">
            <button type="button" class="btn ghost btn-sm" @click="open = false">取消</button>
            <button
              type="button"
              class="btn line btn-sm"
              :disabled="testing || saving || deleting"
              @click="test"
            >
              <RefreshCw v-if="testing" :size="13" class="spin" />
              <ShieldCheck v-else :size="13" />
              <span>{{ testing ? '测试连接中…' : '测试连接' }}</span>
            </button>
            <button
              type="button"
              class="btn btn-sm btn-primary"
              :disabled="testing || saving || deleting"
              @click="save"
            >
              {{ saving ? '保存中…' : '保存数据源' }}
            </button>
          </div>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.datasources-page {
  width: 100%;
  max-width: 1400px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

/* Page Hero */
.page-hero {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.hero-title-row {
  display: flex;
  align-items: center;
  gap: 12px;
}

.hero-badge-icon {
  width: 40px;
  height: 40px;
  border-radius: 10px;
  background: #eff6ff;
  color: #0052d9;
  border: 1px solid #dbeafe;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.hero-title-row h1 {
  margin: 0;
  font-size: 20px;
  font-weight: 700;
  color: #0f172a;
}

.hero-sub {
  margin: 3px 0 0;
  font-size: 13px;
  color: #64748b;
  line-height: 1.45;
}

/* Stats Overview Bar */
.stats-overview-bar {
  display: flex;
  align-items: center;
  gap: 18px;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 12px 18px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
  flex-wrap: wrap;
}

.stat-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.stat-label {
  font-size: 12.5px;
  color: #64748b;
}

.stat-num {
  font-size: 16px;
  font-weight: 700;
  color: #0f172a;
}

.stat-num.color-green {
  color: #16a34a;
}

.stat-num.color-amber {
  color: #d97706;
}

.stat-num.color-slate {
  color: #64748b;
}

.stat-badges-group {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.stat-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  font-weight: 600;
  padding: 3px 8px;
  border-radius: 4px;
}

.stat-badge.rollback {
  color: #0284c7;
  background: #e0f2fe;
}

.stat-badge.verify {
  color: #475569;
  background: #f1f5f9;
}

.stat-divider {
  width: 1px;
  height: 20px;
  background: #e2e8f0;
}

/* Filter & Search Toolbar */
.ds-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.status-tab-group {
  display: flex;
  align-items: center;
  gap: 4px;
  background: #f1f5f9;
  padding: 3px;
  border-radius: 8px;
  border: 1px solid #e2e8f0;
}

.filter-tab {
  border: none;
  background: transparent;
  padding: 5px 12px;
  border-radius: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: #475569;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  transition: all 0.15s ease;
}

.filter-tab:hover {
  color: #0f172a;
}

.filter-tab.active {
  background: #ffffff;
  color: #0052d9;
  font-weight: 600;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.08);
}

.tab-cnt {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 10px;
  background: #e2e8f0;
  color: #475569;
}

.filter-tab.active .tab-cnt {
  background: #eff6ff;
  color: #0052d9;
}

.tab-cnt.green {
  background: #dcfce7;
  color: #15803d;
}

.tab-cnt.amber {
  background: #fef3c7;
  color: #b45309;
}

.tab-cnt.slate {
  background: #f1f5f9;
  color: #64748b;
}

.toolbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.search-input-wrap {
  position: relative;
  display: flex;
  align-items: center;
  width: 280px;
}

.search-input-wrap input {
  width: 100%;
  padding: 6px 28px 6px 32px !important;
  font-size: 12.5px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
  outline: none;
  transition: border-color 0.15s;
}

.search-input-wrap input:focus {
  border-color: #0052d9;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
}

.search-ico {
  position: absolute;
  left: 10px;
  color: #94a3b8;
  pointer-events: none;
  z-index: 2;
}

.search-clear-btn {
  position: absolute;
  right: 6px;
  border: none;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  padding: 3px;
  display: grid;
  place-items: center;
}

.search-clear-btn:hover {
  color: #475569;
}

.filter-match-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 12px;
  background: #eff6ff;
  border: 1px solid #dbeafe;
  border-radius: 6px;
  font-size: 12px;
  color: #1e40af;
}

.reset-filter-link {
  border: none;
  background: transparent;
  color: #0052d9;
  font-size: 12px;
  font-weight: 550;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
}

.reset-filter-link:hover {
  text-decoration: underline;
}

/* Container Card & Modern Table */
.ds-container-card {
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
  overflow: hidden;
}

.table-scroll-wrap {
  overflow-x: auto;
}

.modern-ds-table {
  width: 100%;
  min-width: 860px;
  border-collapse: collapse;
  font-size: 13.5px;
}

.modern-ds-table th {
  text-align: left;
  padding: 12px 14px;
  font-size: 12px;
  font-weight: 600;
  color: #64748b;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
}

.th-with-hint {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: help;
}

.modern-ds-table td {
  padding: 12px 14px;
  border-bottom: 1px solid #f1f5f9;
  color: #1e293b;
  vertical-align: middle;
}

.ds-table-row {
  cursor: pointer;
  transition: background 0.15s;
}

.ds-table-row:hover {
  background: #f8fbff;
}

.ds-name-cell {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.ds-name-row {
  display: flex;
  align-items: center;
  gap: 7px;
}

.ds-name-text {
  font-size: 14px;
  font-weight: 650;
  color: #0f172a;
}

.ds-ico {
  color: #0052d9;
  flex-shrink: 0;
}

.ds-sub-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: #64748b;
}

.pg-badge {
  font-size: 11px;
  font-weight: 600;
  color: #0369a1;
  background: #e0f2fe;
  padding: 2px 7px;
  border-radius: 4px;
  border: 1px solid #bae6fd;
}

/* Host & DB Split Cell */
.conn-split-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.conn-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  font-size: 12px;
}

.meta-label {
  font-size: 11px;
  font-weight: 600;
  color: #64748b;
  min-width: 28px;
}

.addr-mono {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 12px;
  color: #1e293b;
  background: #f1f5f9;
  border: 1px solid #e2e8f0;
  padding: 1px 6px;
  border-radius: 4px;
  word-break: break-all;
}

.db-name-val {
  font-size: 12px;
  font-weight: 600;
  color: #334155;
  word-break: break-all;
}

.schema-tag {
  font-size: 11px;
  color: #475569;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  padding: 1px 5px;
  border-radius: 3px;
}

/* Status Cell */
.ds-status-cell {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
}

.ds-status-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 550;
  padding: 3px 8px;
  border-radius: 12px;
  border: 1px solid transparent;
  white-space: nowrap;
}

.ds-status-pill.connected {
  background: #dcfce7;
  color: #15803d;
  border-color: #bbf7d0;
}

.ds-status-pill.stale {
  background: #fef3c7;
  color: #b45309;
  border-color: #fde68a;
}

.ds-status-pill.untested {
  background: #f1f5f9;
  color: #64748b;
  border-color: #e2e8f0;
}

.ds-status-pill .dot-indicator {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.status-sub-hint {
  font-size: 10.5px;
  color: #94a3b8;
  padding-left: 2px;
}

/* Referenced Endpoints Cell */
.ref-summary-wrap {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.ref-count-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  font-weight: 600;
  color: #2563eb;
  background: #eff6ff;
  border: 1px solid #dbeafe;
  padding: 1px 6px;
  border-radius: 4px;
}

.ref-capsules-list {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}

.ref-capsule {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11px;
  background: #f8fafc;
  color: #334155;
  border: 1px solid #e2e8f0;
  padding: 1px 6px;
  border-radius: 4px;
  max-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ref-app-name {
  color: #64748b;
  font-weight: 500;
}

.ref-divider {
  color: #cbd5e1;
}

.ref-ep-name {
  font-weight: 600;
  color: #1e293b;
}

.ref-capsule.ref-more {
  background: #f1f5f9;
  color: #475569;
  font-weight: 600;
  cursor: help;
}

.ref-empty {
  font-size: 12px;
  color: #94a3b8;
}

/* Edit Action Button */
.row-edit-btn {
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

.row-edit-btn:hover {
  background: #0052d9;
  color: #ffffff;
  border-color: #0052d9;
  box-shadow: 0 2px 6px rgba(0, 82, 217, 0.22);
}

/* Table Empty & Loading States */
.table-state-box {
  padding: 48px 20px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
}

.table-loading {
  color: #64748b;
  font-size: 13.5px;
}

.loading-spinner {
  color: #0052d9;
}

.table-empty-box h3,
.table-error-box h3 {
  margin: 0;
  font-size: 15px;
  color: #1e293b;
}

.table-empty-box p {
  margin: 0;
  font-size: 13px;
  color: #64748b;
}

.empty-ico {
  color: #94a3b8;
}

.table-error-box .error-ico {
  color: #dc2626;
}

.table-error-box .error-msg {
  color: #b91c1c;
  font-size: 13px;
  margin: 0;
}

/* Modal Dialog */
.ds-edit-dialog {
  width: min(680px, 94vw);
  max-height: 88vh;
  display: flex;
  flex-direction: column;
}

.ds-dialog-body {
  overflow-y: auto;
  flex: 1;
  padding: 18px 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.form-section-box {
  background: #f8fafc;
  border: 1px solid #eef2f7;
  border-radius: 8px;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.section-title {
  font-size: 11.5px;
  font-weight: 700;
  color: #475569;
  text-transform: uppercase;
  letter-spacing: 0.04em;
}

.db-type-selector {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.db-chip {
  border: 1px solid #e2e8f0;
  background: #ffffff;
  padding: 6px 10px;
  border-radius: 6px;
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  cursor: pointer;
}

.db-chip.active {
  border-color: #0052d9;
  background: #eff6ff;
  color: #0052d9;
}

.db-chip .db-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #0052d9;
}

.db-chip.disabled {
  opacity: 0.55;
  cursor: not-allowed;
  background: #f1f5f9;
}

.chip-sub {
  font-size: 10.5px;
  color: #64748b;
}

.form-field-group {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.form-label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  font-weight: 500;
  color: #334155;
}

.req {
  color: #dc2626;
}

.form-label input {
  padding: 7px 10px;
  font-size: 12.5px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #ffffff;
}

.grid-3-cols {
  display: grid;
  grid-template-columns: 2fr 1fr 2fr;
  gap: 10px;
}

.grid-2-cols {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}

.password-input-box {
  position: relative;
  display: flex;
  align-items: center;
}

.password-input-box input {
  width: 100%;
  padding-right: 32px;
}

.pwd-toggle-btn {
  position: absolute;
  right: 6px;
  border: none;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  padding: 4px;
  display: grid;
  place-items: center;
}

.field-hint {
  margin: 0;
  font-size: 11.5px;
  color: #64748b;
  line-height: 1.4;
}

.test-feedback-box {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 8px;
  font-size: 12.5px;
  line-height: 1.5;
}

.test-feedback-box.ok {
  background: #ecfdf5;
  border: 1px solid #a7f3d0;
  color: #065f46;
}

.test-feedback-box.bad {
  background: #fef2f2;
  border: 1px solid #fecaca;
  color: #991b1b;
}

.del-confirm-box {
  background: #fff7ed;
  border: 1px solid #ffedd5;
  border-radius: 8px;
  padding: 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.del-confirm-header {
  display: flex;
  align-items: center;
  gap: 8px;
  color: #c2410c;
  font-size: 13px;
}

.del-warning-desc {
  margin: 0;
  font-size: 12px;
  color: #9a3412;
  line-height: 1.5;
}

.dep-items {
  display: block;
  margin-top: 4px;
  font-weight: 500;
  color: #7c2d12;
}

.del-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 4px;
}

.ds-dialog-footer {
  padding: 14px 20px;
  border-top: 1px solid #eef2f7;
  background: #f8fafc;
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.footer-right-buttons {
  display: flex;
  align-items: center;
  gap: 8px;
}

.spin {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

@media (max-width: 768px) {
  .ds-toolbar {
    flex-direction: column;
    align-items: stretch;
  }
  .search-input-wrap {
    width: 100%;
  }
  .stat-badges-group {
    margin-left: 0;
    width: 100%;
  }
}

@media (max-width: 640px) {
  .grid-3-cols,
  .grid-2-cols {
    grid-template-columns: 1fr;
  }
}
</style>
