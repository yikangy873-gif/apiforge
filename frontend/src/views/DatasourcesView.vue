<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, reactive, ref } from 'vue'
import {
  Database, Plus, CheckCircle2, AlertTriangle, AlertCircle,
  X, RefreshCw, Trash2, ArrowRight, ShieldCheck, Eye, EyeOff
} from 'lucide-vue-next'
import * as api from '../api/client'
import type { ConnectionProof, Datasource, DatasourceReference } from '../types'

const rows = ref<Datasource[]>([])
const loading = ref(true)
const open = ref(false)
const editingId = ref<string | null>(null)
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
  if (row.status === 'connected') return '已连接正常'
  if (row.status === 'stale') return '已修改，待重测'
  return '尚未连接'
}

async function reload() {
  loading.value = true
  try {
    rows.value = await api.listDatasources()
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

onBeforeUnmount(() => {
  window.removeEventListener('keydown', handleKeydown)
})

const connectedCount = computed(() => rows.value.filter(r => r.status === 'connected').length)
const staleCount = computed(() => rows.value.filter(r => r.status === 'stale').length)

function blank() {
  editingId.value = null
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
  references.value = row.references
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
  const port = Number(form.port)
  const body = {
    name: form.name.trim(),
    dbType: 'postgresql' as const,
    host: form.host.trim(),
    port,
    database: form.database.trim(),
    schema: form.schema.trim(),
    username: form.username.trim(),
    password: passwordDirty.value || !editingId.value ? password.value : '',
    options: form.options.trim(),
  }
  if (!form.name.trim()) {
    error.value = '请填写数据源名称'
    return
  }
  if (!editingId.value && !password.value) {
    error.value = '新建时要填写密码。密码保存后不会回显，也不会写入页面日志。'
    return
  }
  const canProve = Boolean(proof.value && testedSnap.value === snap.value)
  saving.value = true
  try {
    if (editingId.value) {
      await api.updateDatasource(editingId.value, body, canProve ? proof.value ?? undefined : undefined)
    } else {
      await api.createDatasource(body, canProve ? proof.value ?? undefined : undefined)
    }
    open.value = false
    await reload()
  } catch (err) {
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
            <p class="hero-sub">连上即可保存，支持事务安全测试自动回滚。仅支持 PostgreSQL 12 及以上版本。</p>
          </div>
        </div>
      </div>

      <button class="btn btn-primary" @click="blank">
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
        <span class="stat-label">连接正常</span>
        <span class="stat-num color-green">{{ connectedCount }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">待重测配置</span>
        <span class="stat-num color-amber">{{ staleCount }}</span>
      </div>
      <div class="stat-divider"></div>
      <div class="stat-item">
        <span class="stat-label">安全保障</span>
        <span class="stat-badge"><ShieldCheck :size="12" /> 事务自动回滚保护</span>
      </div>
    </div>

    <!-- Datasources Table Card -->
    <section class="ds-container-card">
      <div v-if="loading" class="table-loading">
        <p>正在加载数据源列表…</p>
      </div>
      <div v-else-if="rows.length" class="table-scroll-wrap">
        <table class="modern-ds-table">
          <thead>
            <tr>
              <th style="min-width: 160px">数据源名称</th>
              <th style="width: 120px">数据库类型</th>
              <th style="min-width: 240px">连接地址与库</th>
              <th style="width: 140px">连接状态</th>
              <th style="min-width: 200px">关联被引用接口</th>
              <th style="width: 100px; min-width: 100px; text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in rows" :key="row.id" class="ds-table-row" @click="edit(row)">
              <td>
                <div class="ds-name-box">
                  <Database :size="14" class="ds-ico" />
                  <strong>{{ row.name }}</strong>
                </div>
              </td>
              <td>
                <span class="pg-badge">PostgreSQL</span>
              </td>
              <td>
                <code class="addr-mono">{{ row.host }}:{{ row.port }} / {{ row.database }} ({{ row.schema || 'public' }})</code>
              </td>
              <td>
                <span
                  :class="[
                    'ds-status-pill',
                    row.status === 'connected' ? 'connected' : row.status === 'stale' ? 'stale' : 'disconnected'
                  ]"
                >
                  <span class="dot-indicator"></span>
                  {{ statusText(row) }}
                </span>
              </td>
              <td>
                <div v-if="row.references && row.references.length" class="ref-tags-wrap">
                  <span
                    v-for="(refItem, idx) in row.references.slice(0, 3)"
                    :key="idx"
                    class="ref-tag"
                    :title="`${refItem.appName} / ${refItem.endpointName}`"
                  >
                    {{ refItem.endpointName }}
                  </span>
                  <span v-if="row.references.length > 3" class="ref-tag more">
                    +{{ row.references.length - 3 }}
                  </span>
                </div>
                <span v-else class="ref-empty">无关联接口</span>
              </td>
              <td style="text-align: right; white-space: nowrap">
                <button class="row-edit-btn" title="编辑数据源配置" @click.stop="edit(row)">
                  <span>编辑</span>
                  <ArrowRight :size="12" />
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- Empty state -->
      <div v-else class="table-empty-box">
        <Database :size="36" class="empty-ico" />
        <h3>尚未添加任何数据库数据源</h3>
        <p>配置并连接 PostgreSQL 数据源后，可在接口工作台中编写 SQL 脚本并查询数据。</p>
        <button class="btn" @click="blank">
          <Plus :size="14" /> 立即新增数据源
        </button>
      </div>
    </section>

    <!-- Create / Edit Modal Dialog -->
    <div v-if="open" class="modal-shade" @click.self="open = false">
      <section class="modal-dialog ds-edit-dialog" role="dialog" aria-modal="true" :aria-label="editingId ? '编辑数据源' : '新增数据源'">
        <div class="dialog-header">
          <div class="dialog-title-group">
            <Database :size="18" class="dialog-ico" />
            <div>
              <h3>{{ editingId ? '编辑数据源配置' : '新增 PostgreSQL 数据源' }}</h3>
              <p class="dialog-desc">配置数据库连接信息，密码保存后脱敏加密，不写入界面日志</p>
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
            <span class="section-title">连接基本信息</span>
            <div class="form-field-group">
              <label class="form-label">
                <span>数据源名称 <b class="req">*</b></span>
                <input v-model="form.name" placeholder="例如：核心业务数据库、CRM 数据源" />
              </label>
            </div>

            <div class="grid-4-cols">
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
              <label class="form-label">
                <span>模式 (Schema)</span>
                <input v-model="form.schema" placeholder="public" @input="onConnectionInput" />
              </label>
            </div>

            <label class="form-label" style="margin-top: 10px">
              <span>高级连接选项 (Options)</span>
              <input v-model="form.options" placeholder="例如：sslmode=require&connect_timeout=10，没有可留空" @input="onConnectionInput" />
            </label>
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
                  <button type="button" class="pwd-toggle-btn" @click="showPassword = !showPassword">
                    <EyeOff v-if="showPassword" :size="14" />
                    <Eye v-else :size="14" />
                  </button>
                </div>
              </label>
            </div>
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
              <button class="btn ghost btn-sm" @click="confirmDelete = false">取消</button>
              <button class="btn danger btn-sm" :disabled="deleting" @click="remove">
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
  margin: 0;
}

/* Page Hero */
.page-hero {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 16px;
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
  margin-bottom: 20px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
}

.stat-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.stat-label {
  font-size: 12px;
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

.stat-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  font-weight: 600;
  color: #0284c7;
  background: #e0f2fe;
  padding: 2px 8px;
  border-radius: 4px;
}

.stat-divider {
  width: 1px;
  height: 20px;
  background: #e2e8f0;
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
  min-width: 760px;
  border-collapse: collapse;
  font-size: 13.5px;
}

.modern-ds-table th {
  text-align: left;
  padding: 12px 16px;
  font-size: 12px;
  font-weight: 600;
  color: #64748b;
  background: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
}

.modern-ds-table td {
  padding: 14px 16px;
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

.ds-name-box {
  display: flex;
  align-items: center;
  gap: 8px;
}

.ds-ico {
  color: #0052d9;
}

.pg-badge {
  font-size: 11px;
  font-weight: 600;
  color: #0369a1;
  background: #e0f2fe;
  padding: 2px 7px;
  border-radius: 4px;
}

.addr-mono {
  font-family: ui-monospace, "SF Mono", Menlo, monospace;
  font-size: 12px;
  color: #334155;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  padding: 2px 6px;
  border-radius: 4px;
}

.ds-status-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 500;
  padding: 3px 8px;
  border-radius: 12px;
}

.ds-status-pill.connected {
  background: #dcfce7;
  color: #15803d;
}

.ds-status-pill.stale {
  background: #fef3c7;
  color: #b45309;
}

.ds-status-pill.disconnected {
  background: #f1f5f9;
  color: #64748b;
}

.ds-status-pill .dot-indicator {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.ref-tags-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.ref-tag {
  font-size: 11px;
  background: #eff6ff;
  color: #1e40af;
  border: 1px solid #dbeafe;
  padding: 1px 6px;
  border-radius: 4px;
  max-width: 130px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ref-tag.more {
  background: #f1f5f9;
  color: #64748b;
  border-color: #e2e8f0;
}

.ref-empty {
  font-size: 12px;
  color: #94a3b8;
}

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
  box-shadow: 0 2px 8px rgba(0, 82, 217, 0.22);
}

.row-edit-btn:hover svg {
  transform: translateX(2px);
}

/* Modal Dialog */
.ds-edit-dialog {
  width: min(640px, 94vw);
}

.ds-dialog-body {
  gap: 16px;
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

.grid-4-cols {
  display: grid;
  grid-template-columns: 2fr 1fr 2fr 1.5fr;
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

.table-loading {
  padding: 40px;
  text-align: center;
  color: #64748b;
  font-size: 13px;
}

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

@media (max-width: 640px) {
  .grid-4-cols,
  .grid-2-cols {
    grid-template-columns: 1fr;
  }
}
</style>
