<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import {
  listConnections,
  createConnection,
  updateConnection,
  deleteConnection
} from '@/api/connections'
import type { Connection, ConnectionFormData } from '@/types/connection'
import ConnectionDrawer from '@/components/connections/ConnectionDrawer.vue'
import StatusBadge from '@/components/common/StatusBadge.vue'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import EmptyState from '@/components/common/EmptyState.vue'
import ErrorAlert from '@/components/common/ErrorAlert.vue'
import LoadingState from '@/components/common/LoadingState.vue'

const router = useRouter()

const loading = ref(false)
const connections = ref<Connection[]>([])
const searchQuery = ref('')
const viewError = ref<unknown>(null)

// Drawer state
const drawerOpen = ref(false)
const editingConnection = ref<Connection | null>(null)
const drawerSaving = ref(false)
const drawerSaveError = ref<unknown>(null)
const drawerSaveSuccessMsg = ref('')
const saveReceiptToken = ref(0)

// Delete confirm state
const deleteDialogOpen = ref(false)
const deletingConnection = ref<Connection | null>(null)
const deletingLoading = ref(false)
const deleteError = ref<unknown>(null)

async function loadConnections() {
  loading.value = true
  viewError.value = null
  try {
    const list = await listConnections()
    connections.value = list
  } catch (err) {
    viewError.value = err
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  loadConnections()
})

const filteredConnections = computed(() => {
  const q = searchQuery.value.trim().toLowerCase()
  if (!q) return connections.value
  return connections.value.filter(
    (c) =>
      c.name.toLowerCase().includes(q) ||
      c.modelId.toLowerCase().includes(q) ||
      c.baseUrl.toLowerCase().includes(q)
  )
})

function openCreateDrawer() {
  editingConnection.value = null
  drawerSaveError.value = null
  drawerSaveSuccessMsg.value = ''
  drawerOpen.value = true
}

function openEditDrawer(conn: Connection) {
  editingConnection.value = conn
  drawerSaveError.value = null
  drawerSaveSuccessMsg.value = ''
  drawerOpen.value = true
}

function closeDrawer() {
  drawerOpen.value = false
  editingConnection.value = null
  drawerSaveError.value = null
  drawerSaveSuccessMsg.value = ''
  saveReceiptToken.value = 0
}

async function handleSaveConnection(data: ConnectionFormData) {
  if (drawerSaving.value) return
  drawerSaving.value = true
  drawerSaveError.value = null
  drawerSaveSuccessMsg.value = ''

  try {
    let savedConn: Connection
    if (data.id) {
      savedConn = await updateConnection(data.id, data)
    } else {
      savedConn = await createConnection(data)
    }

    // Keep drawer open, switch to editing the saved connection
    editingConnection.value = savedConn
    saveReceiptToken.value++
    drawerSaveSuccessMsg.value = '配置已保存。请完成两项测试后再开启启用。'

    // Refresh list in background
    await loadConnections()
  } catch (err) {
    drawerSaveError.value = err
  } finally {
    drawerSaving.value = false
  }
}

function handleConnectionUpdated(updated: Connection) {
  editingConnection.value = updated
  const idx = connections.value.findIndex((c) => c.id === updated.id)
  if (idx !== -1) {
    connections.value[idx] = updated
  }
}

function confirmDelete(conn: Connection) {
  deletingConnection.value = conn
  deleteError.value = null
  deleteDialogOpen.value = true
}

async function handleDelete() {
  if (!deletingConnection.value || deletingLoading.value) return
  deletingLoading.value = true
  deleteError.value = null

  try {
    await deleteConnection(
      deletingConnection.value.id,
      deletingConnection.value.version
    )
    deleteDialogOpen.value = false
    deletingConnection.value = null
    await loadConnections()
  } catch (err) {
    deleteError.value = err
  } finally {
    deletingLoading.value = false
  }
}

function navigateToAgents() {
  router.push('/agents')
}
</script>

<template>
  <div class="models-view">
    <!-- Breadcrumb & Header -->
    <div class="page-header">
      <div class="breadcrumb">系统管理 / 模型服务</div>
      <h1 class="page-title">模型服务</h1>
      <p class="page-subtitle">连接你自己的模型，为不同 Agent 分别配置使用。</p>
    </div>

    <ErrorAlert
      v-if="viewError"
      :error="viewError"
      @dismiss="viewError = null"
    />

    <!-- Action Bar -->
    <div class="action-bar">
      <div class="search-box">
        <svg
          class="search-icon"
          viewBox="0 0 24 24"
          width="16"
          height="16"
          fill="none"
          stroke="currentColor"
          stroke-width="2"
        >
          <circle cx="11" cy="11" r="8" />
          <line x1="21" y1="21" x2="16.65" y2="16.65" />
        </svg>
        <input
          v-model="searchQuery"
          type="search"
          class="search-input"
          placeholder="搜索连接名称或模型"
        />
      </div>

      <button
        type="button"
        class="btn btn-primary"
        @click="openCreateDrawer"
      >
        <span>+ 新增连接</span>
      </button>
    </div>

    <!-- Loading State -->
    <LoadingState v-if="loading" text="正在加载模型连接列表..." />

    <!-- Table Card -->
    <div v-else-if="connections.length > 0" class="card table-card">
      <div class="table-container">
        <table class="data-table">
          <thead>
            <tr>
              <th>连接名称 / 模型</th>
              <th>协议</th>
              <th>测试状态</th>
              <th>启用状态</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="conn in filteredConnections"
              :key="conn.id"
            >
              <td>
                <div class="model-name-col">
                  <div class="model-main-name">{{ conn.name }}</div>
                  <div class="model-id-sub">{{ conn.modelId }}</div>
                </div>
              </td>
              <td>
                <span class="protocol-badge">
                  {{
                    conn.protocol === 'chat_completions'
                      ? 'Chat Completions'
                      : 'Responses'
                  }}
                </span>
              </td>
              <td>
                <div class="test-badges">
                  <span class="test-item">
                    连接:
                    <StatusBadge :status="conn.connectionTest" type="test" />
                  </span>
                  <span class="test-item">
                    输出:
                    <StatusBadge :status="conn.outputTest" type="test" />
                  </span>
                </div>
              </td>
              <td>
                <StatusBadge :status="conn.enabled" type="enabled" />
              </td>
              <td style="text-align: right">
                <div class="table-actions">
                  <button
                    type="button"
                    class="btn btn-link"
                    @click="openEditDrawer(conn)"
                  >
                    编辑
                  </button>
                  <button
                    type="button"
                    class="btn btn-link danger"
                    @click="confirmDelete(conn)"
                  >
                    删除
                  </button>
                </div>
              </td>
            </tr>

            <tr v-if="filteredConnections.length === 0">
              <td colspan="5" style="text-align: center; color: var(--color-text-muted); padding: 2rem;">
                未匹配到搜索结果
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="table-footer">
        <span>共 {{ connections.length }} 个模型连接</span>
      </div>
    </div>

    <!-- Empty State -->
    <EmptyState
      v-else
      title="暂无模型连接"
      description="连接部署服务器可访问的大语言模型（如自建网关或兼容端点），配置并测试通过后即可提供给各 Agent 绑定使用。"
      action-text="+ 新增第一个模型连接"
      @action="openCreateDrawer"
    />

    <!-- SQL Agent Guiding Card -->
    <div class="card sql-agent-card">
      <div class="agent-card-header">
        <div class="agent-icon-wrapper">
          <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="#2563eb" stroke-width="2">
            <polyline points="16 18 22 12 16 6" />
            <polyline points="8 6 2 12 8 18" />
          </svg>
        </div>
        <div class="agent-title-block">
          <h3 class="agent-card-title">SQL 接口 Agent</h3>
          <p class="agent-card-sub">根据表结构和业务需求生成 SQL 与接口配置</p>
        </div>
      </div>

      <div class="agent-card-body">
        <div class="scoped-notice">
          <span class="notice-icon">ℹ️</span>
          <span class="notice-text">
            SQL Agent 模型配置按<strong>接入系统（Client）</strong>与<strong>租户（Tenant）</strong>独立绑定与授权，不设无作用域的全局默认。请前往 Agent 配置页进行细粒度绑定。
          </span>
        </div>

        <div class="agent-action-row">
          <span class="agent-state-hint">连接与输出能力测试通过后，即可在 Agent 配置中分配给租户。</span>
          <button
            type="button"
            class="btn btn-secondary"
            @click="navigateToAgents"
          >
            前往 Agent 配置 →
          </button>
        </div>
      </div>

      <div class="agent-card-footer">
        <span>ℹ️ 模型配置集中管理，业务系统通过后端安全凭据接入。</span>
      </div>
    </div>

    <!-- Drawer -->
    <ConnectionDrawer
      :open="drawerOpen"
      :connection="editingConnection"
      :saving="drawerSaving"
      :save-error="drawerSaveError"
      :save-success-msg="drawerSaveSuccessMsg"
      :save-receipt-token="saveReceiptToken"
      @close="closeDrawer"
      @save="handleSaveConnection"
      @updated="handleConnectionUpdated"
      @clear-error="drawerSaveError = null"
    />

    <!-- Delete Confirmation Dialog -->
    <ConfirmDialog
      :open="deleteDialogOpen"
      title="确认删除模型连接"
      :message="`确定要删除模型连接「${deletingConnection?.name}」吗？如果该连接已被接入系统授权或 Agent 绑定，服务器将拒绝删除。`"
      confirm-text="确认删除"
      danger
      :loading="deletingLoading"
      :error="deleteError"
      @confirm="handleDelete"
      @cancel="deleteDialogOpen = false"
      @clear-error="deleteError = null"
    />
  </div>
</template>

<style scoped>
.models-view {
  padding: 1.5rem 2rem;
  max-width: 1200px;
  margin: 0 auto;
}

@media (max-width: 480px) {
  .models-view {
    padding: 1rem 0.75rem;
  }
}

.page-header {
  margin-bottom: 1.5rem;
}

.breadcrumb {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  margin-bottom: 0.375rem;
}

.page-title {
  font-size: 1.375rem;
  font-weight: 700;
  color: var(--color-text-main);
  letter-spacing: -0.01em;
}

.page-subtitle {
  font-size: 0.875rem;
  color: var(--color-text-sub);
  margin-top: 0.25rem;
}

.action-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 1rem;
  margin-bottom: 1.25rem;
}

.search-box {
  position: relative;
  width: 100%;
  max-width: 380px;
}

.search-icon {
  position: absolute;
  left: 0.75rem;
  top: 50%;
  transform: translateY(-50%);
  color: var(--color-text-muted);
}

.search-input {
  width: 100%;
  padding: 0.5rem 0.75rem 0.5rem 2.25rem;
  font-size: 0.875rem;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  background-color: #ffffff;
  outline: none;
}

.search-input:focus {
  border-color: var(--color-primary);
  box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.2);
}

.table-card {
  padding: 0;
  margin-bottom: 1.5rem;
}

.table-container {
  border: none;
  border-radius: var(--radius-lg) var(--radius-lg) 0 0;
  overflow-x: auto;
  -webkit-overflow-scrolling: touch;
}

.model-name-col {
  display: flex;
  flex-direction: column;
}

.model-main-name {
  font-weight: 600;
  color: var(--color-text-main);
}

.model-id-sub {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  font-family: monospace;
}

.protocol-badge {
  font-size: 0.75rem;
  color: #1e40af;
  background-color: #dbeafe;
  padding: 0.15rem 0.5rem;
  border-radius: var(--radius-sm);
  font-weight: 500;
}

.test-badges {
  display: flex;
  flex-direction: column;
  gap: 0.25rem;
}

.test-item {
  font-size: 0.75rem;
  color: var(--color-text-sub);
  display: flex;
  align-items: center;
  gap: 0.375rem;
}

.table-actions {
  display: inline-flex;
  gap: 0.25rem;
}

.btn-link.danger {
  color: var(--color-danger);
}

.btn-link.danger:hover {
  color: #b91c1c;
}

.table-footer {
  padding: 0.75rem 1rem;
  font-size: 0.75rem;
  color: var(--color-text-muted);
  border-top: 1px solid var(--color-border);
  background-color: #f8fafc;
  border-radius: 0 0 var(--radius-lg) var(--radius-lg);
}

.sql-agent-card {
  margin-top: 1.5rem;
  border-left: 4px solid var(--color-primary);
}

.agent-card-header {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  margin-bottom: 1rem;
}

.agent-icon-wrapper {
  width: 36px;
  height: 36px;
  background-color: #eff6ff;
  border-radius: var(--radius-md);
  display: flex;
  align-items: center;
  justify-content: center;
}

.agent-card-title {
  font-size: 1rem;
  font-weight: 600;
  color: var(--color-text-main);
}

.agent-card-sub {
  font-size: 0.8125rem;
  color: var(--color-text-sub);
}

.agent-card-body {
  margin-bottom: 1rem;
}

.scoped-notice {
  background-color: #f8fafc;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  padding: 0.75rem 1rem;
  font-size: 0.8125rem;
  color: var(--color-text-sub);
  display: flex;
  align-items: flex-start;
  gap: 0.5rem;
  line-height: 1.5;
  margin-bottom: 1rem;
}

.agent-action-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.5rem;
}

.agent-state-hint {
  font-size: 0.8125rem;
  color: var(--color-text-muted);
}

.agent-card-footer {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  border-top: 1px solid #f1f5f9;
  padding-top: 0.75rem;
}
</style>
