<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import {
  listClients,
  createClient,
  updateClient,
  rotateClientCredential,
  deleteClient
} from '@/api/clients'
import { listConnections } from '@/api/connections'
import type {
  Client,
  ClientCreatePayload,
  ClientUpdatePayload
} from '@/types/client'
import type { Connection } from '@/types/connection'
import { useDialogFocus } from '@/utils/dialog'
import StatusBadge from '@/components/common/StatusBadge.vue'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import CredentialModal from '@/components/common/CredentialModal.vue'
import EmptyState from '@/components/common/EmptyState.vue'
import ErrorAlert from '@/components/common/ErrorAlert.vue'
import LoadingState from '@/components/common/LoadingState.vue'

const loading = ref(false)
const clients = ref<Client[]>([])
const connections = ref<Connection[]>([])
const viewError = ref<unknown>(null)

// Client Form Modal state
const clientModalOpen = ref(false)
const clientModalRef = ref<HTMLElement | null>(null)
const clientModalSaving = ref(false)
const clientModalError = ref<unknown>(null)
const isEditing = ref(false)
const editingClientId = ref('')
const editingVersion = ref(1)

const form = reactive({
  name: '',
  tenantIdsInput: '', // comma or newline separated
  modelProfileIds: [] as string[],
  maxConcurrent: 1, // 1..2
  enabled: true
})

// Once-only Credential Modal state
const credentialModalOpen = ref(false)
const credentialTargetName = ref('')
const currentCredential = ref('') // CLEARED ON CLOSE

// Rotate Confirm Dialog state
const rotateDialogOpen = ref(false)
const rotatingClient = ref<Client | null>(null)
const rotateLoading = ref(false)
const rotateError = ref<unknown>(null)

// Delete Confirm Dialog state
const deleteDialogOpen = ref(false)
const deletingClient = ref<Client | null>(null)
const deleteLoading = ref(false)
const deleteError = ref<unknown>(null)

// Focus trap for client add/edit modal
useDialogFocus({
  open: clientModalOpen,
  dialogRef: clientModalRef,
  isBusy: () => clientModalSaving.value,
  onEscape: () => {
    if (!clientModalSaving.value) closeClientModal()
  }
})

async function loadData() {
  loading.value = true
  viewError.value = null
  try {
    const [clientList, connList] = await Promise.all([
      listClients(),
      listConnections()
    ])
    clients.value = clientList
    connections.value = connList
  } catch (err) {
    viewError.value = err
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  loadData()
})

function openCreateModal() {
  isEditing.value = false
  editingClientId.value = ''
  editingVersion.value = 1
  form.name = ''
  form.tenantIdsInput = ''
  form.modelProfileIds = []
  form.maxConcurrent = 1
  form.enabled = true
  clientModalError.value = null
  clientModalOpen.value = true
}

function openEditModal(client: Client) {
  isEditing.value = true
  editingClientId.value = client.id
  editingVersion.value = client.version
  form.name = client.name
  form.tenantIdsInput = client.tenantIds.join(', ')
  form.modelProfileIds = [...client.modelProfileIds]
  form.maxConcurrent = client.maxConcurrent
  form.enabled = client.enabled
  clientModalError.value = null
  clientModalOpen.value = true
}

function closeClientModal(force: boolean | Event = false) {
  if (clientModalSaving.value && force !== true) return
  clientModalOpen.value = false
  clientModalError.value = null
}

function parseTenantIds(input: string): string[] {
  return input
    .split(/[\n,，]+/)
    .map((s) => s.trim())
    .filter((s) => s.length > 0)
}

async function handleSaveClient() {
  if (clientModalSaving.value) return
  clientModalError.value = null

  const name = form.name.trim()
  if (!name) {
    clientModalError.value = new Error('请填写接入系统名称')
    return
  }

  const tenantIds = parseTenantIds(form.tenantIdsInput)
  if (tenantIds.length === 0) {
    clientModalError.value = new Error('请至少配置一个允许的租户 ID')
    return
  }

  clientModalSaving.value = true
  try {
    if (isEditing.value) {
      const payload: ClientUpdatePayload = {
        name,
        tenantIds,
        modelProfileIds: form.modelProfileIds,
        maxConcurrent: Number(form.maxConcurrent) === 2 ? 2 : 1,
        enabled: form.enabled,
        version: editingVersion.value
      }
      await updateClient(editingClientId.value, payload)
      closeClientModal(true)
      await loadData()
    } else {
      const payload: ClientCreatePayload = {
        name,
        tenantIds,
        modelProfileIds: form.modelProfileIds,
        maxConcurrent: Number(form.maxConcurrent) === 2 ? 2 : 1,
        enabled: form.enabled
      }
      const res = await createClient(payload)
      closeClientModal(true)

      // Show credential once immediately!
      credentialTargetName.value = res.client.name
      currentCredential.value = res.credential
      credentialModalOpen.value = true

      try {
        await loadData()
      } catch {
        // Do not let background list reload failure conceal the credential modal
      }
    }
  } catch (err) {
    clientModalError.value = err
  } finally {
    clientModalSaving.value = false
  }
}

function promptRotate(client: Client) {
  rotatingClient.value = client
  rotateError.value = null
  rotateDialogOpen.value = true
}

async function handleConfirmRotate() {
  if (!rotatingClient.value || rotateLoading.value) return
  rotateLoading.value = true
  rotateError.value = null

  try {
    const res = await rotateClientCredential(
      rotatingClient.value.id,
      rotatingClient.value.version
    )
    rotateDialogOpen.value = false
    rotatingClient.value = null

    // Show new credential once immediately!
    credentialTargetName.value = res.client.name
    currentCredential.value = res.credential
    credentialModalOpen.value = true

    try {
      await loadData()
    } catch {
      // ignore
    }
  } catch (err) {
    rotateError.value = err
  } finally {
    rotateLoading.value = false
  }
}

function handleCloseCredential() {
  // Clear credential immediately
  currentCredential.value = ''
  credentialModalOpen.value = false
}

function promptDelete(client: Client) {
  deletingClient.value = client
  deleteError.value = null
  deleteDialogOpen.value = true
}

async function handleConfirmDelete() {
  if (!deletingClient.value || deleteLoading.value) return
  deleteLoading.value = true
  deleteError.value = null

  try {
    await deleteClient(deletingClient.value.id, deletingClient.value.version)
    deleteDialogOpen.value = false
    deletingClient.value = null
    await loadData()
  } catch (err) {
    deleteError.value = err
  } finally {
    deleteLoading.value = false
  }
}

function getModelNames(ids: string[]): string {
  if (!ids || ids.length === 0) return '未授权模型'
  return ids
    .map((id) => {
      const conn = connections.value.find((c) => c.id === id)
      return conn ? conn.name : id
    })
    .join('、')
}
</script>

<template>
  <div class="clients-view">
    <!-- Header -->
    <div class="page-header">
      <div class="breadcrumb">系统管理 / 接入系统</div>
      <div class="header-action-row">
        <div>
          <h1 class="page-title">接入系统</h1>
          <p class="page-subtitle">
            管理调用公共 Agent 服务的业务系统凭据、租户白名单与并发配额。
          </p>
        </div>
        <button
          type="button"
          class="btn btn-primary"
          @click="openCreateModal"
        >
          <span>+ 新增接入系统</span>
        </button>
      </div>
    </div>

    <ErrorAlert
      v-if="viewError"
      :error="viewError"
      @dismiss="viewError = null"
    />

    <LoadingState v-if="loading" text="正在加载接入系统列表..." />

    <!-- Table Card -->
    <div v-else-if="clients.length > 0" class="card table-card">
      <div class="table-container">
        <table class="data-table">
          <thead>
            <tr>
              <th>系统名称 / Client ID</th>
              <th>授权租户范围</th>
              <th>授权模型连接</th>
              <th>最大并发</th>
              <th>状态</th>
              <th>创建时间</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="c in clients" :key="c.id">
              <td>
                <div class="client-name">{{ c.name }}</div>
                <div class="client-id">{{ c.id }}</div>
              </td>
              <td>
                <div class="tenant-tags">
                  <span
                    v-for="t in c.tenantIds"
                    :key="t"
                    class="tenant-tag"
                  >
                    {{ t }}
                  </span>
                </div>
              </td>
              <td>
                <div class="models-text">
                  {{ getModelNames(c.modelProfileIds) }}
                </div>
              </td>
              <td>
                <span class="concurrency-badge">{{ c.maxConcurrent }} 并发</span>
              </td>
              <td>
                <StatusBadge :status="c.enabled" type="enabled" />
              </td>
              <td>
                <span class="time-text">{{ c.createdAt ? new Date(c.createdAt).toLocaleDateString() : '-' }}</span>
              </td>
              <td style="text-align: right">
                <div class="actions-group">
                  <button
                    type="button"
                    class="btn btn-link"
                    @click="openEditModal(c)"
                  >
                    编辑
                  </button>
                  <button
                    type="button"
                    class="btn btn-link"
                    @click="promptRotate(c)"
                  >
                    轮换凭据
                  </button>
                  <button
                    type="button"
                    class="btn btn-link danger"
                    @click="promptDelete(c)"
                  >
                    删除
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="table-footer">
        <span>共 {{ clients.length }} 个接入系统</span>
      </div>
    </div>

    <!-- Empty State -->
    <EmptyState
      v-else
      title="暂无接入系统"
      description="注册您的业务系统客户端（例如接口配置系统后端），生成专用凭据并限定允许访问的租户与模型连接。"
      action-text="+ 新增第一个接入系统"
      @action="openCreateModal"
    />

    <!-- Add/Edit Modal -->
    <div
      v-if="clientModalOpen"
      class="modal-backdrop"
      @click.self="!clientModalSaving && closeClientModal()"
    >
      <div
        ref="clientModalRef"
        class="modal-dialog client-dialog"
        role="dialog"
        aria-modal="true"
        aria-labelledby="client-dialog-title"
      >
        <div class="modal-header">
          <h3 id="client-dialog-title" class="modal-title">
            {{ isEditing ? '编辑接入系统' : '新增接入系统' }}
          </h3>
          <button
            type="button"
            class="close-btn"
            aria-label="关闭"
            :disabled="clientModalSaving"
            @click="closeClientModal"
          >
            ✕
          </button>
        </div>

        <form class="modal-body" @submit.prevent="handleSaveClient">
          <ErrorAlert
            v-if="clientModalError"
            :error="clientModalError"
            @dismiss="clientModalError = null"
          />

          <div class="form-group">
            <label class="form-label required" for="client-name">系统名称</label>
            <input
              id="client-name"
              v-model="form.name"
              type="text"
              class="form-input"
              placeholder="例如：接口配置系统生产环境"
              required
              :disabled="clientModalSaving"
            />
          </div>

          <div class="form-group">
            <label class="form-label required" for="client-tenants">授权租户列表</label>
            <input
              id="client-tenants"
              v-model="form.tenantIdsInput"
              type="text"
              class="form-input"
              placeholder="输入租户 ID，多个用逗号隔开，例如：tenant-a, tenant-b"
              required
              :disabled="clientModalSaving"
            />
            <p class="form-hint">
              只有声明并获授权的租户发起的 Agent 请求才会被允许处理。
            </p>
          </div>

          <div class="form-group">
            <label class="form-label">授权模型连接</label>
            <div class="models-checkbox-list">
              <label
                v-for="conn in connections"
                :key="conn.id"
                class="checkbox-item"
              >
                <input
                  v-model="form.modelProfileIds"
                  type="checkbox"
                  :value="conn.id"
                  :disabled="clientModalSaving"
                />
                <span class="checkbox-name">{{ conn.name }}</span>
                <span class="checkbox-sub">({{ conn.modelId }})</span>
              </label>
              <div v-if="connections.length === 0" class="no-models-hint">
                暂无已配置的模型连接，可稍后在模型服务中添加。
              </div>
            </div>
            <p class="form-hint">勾选此系统允许调用的模型连接。</p>
          </div>

          <div class="grid-2">
            <div class="form-group">
              <label class="form-label required" for="client-concurrent">最大并发任务数 (1..2)</label>
              <select
                id="client-concurrent"
                v-model.number="form.maxConcurrent"
                class="form-select"
                :disabled="clientModalSaving"
              >
                <option :value="1">1 并发任务</option>
                <option :value="2">2 并发任务</option>
              </select>
            </div>

            <div class="form-group">
              <label class="form-label">状态</label>
              <div class="status-toggle-wrap">
                <label class="switch">
                  <input
                    v-model="form.enabled"
                    type="checkbox"
                    :disabled="clientModalSaving"
                  />
                  <span class="slider" />
                </label>
                <span class="status-toggle-text">{{ form.enabled ? '已启用' : '已停用' }}</span>
              </div>
            </div>
          </div>

          <div class="modal-footer">
            <button
              type="button"
              class="btn btn-secondary"
              :disabled="clientModalSaving"
              @click="closeClientModal"
            >
              取消
            </button>
            <button
              type="submit"
              class="btn btn-primary"
              :disabled="clientModalSaving"
            >
              {{ clientModalSaving ? '提交中...' : (isEditing ? '保存修改' : '创建并生成凭据') }}
            </button>
          </div>
        </form>
      </div>
    </div>

    <!-- Rotate Credential Confirmation Dialog -->
    <ConfirmDialog
      :open="rotateDialogOpen"
      title="警告：确认轮换调用凭据"
      :message="`确定要为接入系统「${rotatingClient?.name}」轮换凭据吗？\n\n⚠️ 轮换后，原调用凭据将立即使所有业务系统失效！新凭据只会在接下来的弹窗中展示一次，请确保已准备好及时更新调用方配置。`"
      confirm-text="确认轮换凭据"
      danger
      :loading="rotateLoading"
      :error="rotateError"
      @confirm="handleConfirmRotate"
      @cancel="rotateDialogOpen = false"
      @clear-error="rotateError = null"
    />

    <!-- Delete Confirmation Dialog -->
    <ConfirmDialog
      :open="deleteDialogOpen"
      title="确认删除接入系统"
      :message="`确定要删除接入系统「${deletingClient?.name}」吗？如果该接入系统当前处于启用状态或有活跃关联引用，服务器将拒绝删除。`"
      confirm-text="确认删除"
      danger
      :loading="deleteLoading"
      :error="deleteError"
      @confirm="handleConfirmDelete"
      @cancel="deleteDialogOpen = false"
      @clear-error="deleteError = null"
    />

    <!-- Once-only Credential Modal -->
    <CredentialModal
      :open="credentialModalOpen"
      :client-name="credentialTargetName"
      :credential="currentCredential"
      @close="handleCloseCredential"
    />
  </div>
</template>

<style scoped>
.clients-view {
  padding: 1.5rem 2rem;
  max-width: 1200px;
  margin: 0 auto;
}

@media (max-width: 480px) {
  .clients-view {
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

.header-action-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-end;
  gap: 1rem;
  flex-wrap: wrap;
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

.table-card {
  padding: 0;
  margin-bottom: 1.5rem;
}

.table-container {
  overflow-x: auto;
  -webkit-overflow-scrolling: touch;
}

.client-name {
  font-weight: 600;
  color: var(--color-text-main);
}

.client-id {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  font-family: monospace;
}

.tenant-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 0.25rem;
}

.tenant-tag {
  background-color: #f1f5f9;
  border-radius: 4px;
  padding: 0.1rem 0.4rem;
  font-size: 0.75rem;
  font-family: monospace;
  color: var(--color-text-sub);
}

.models-text {
  font-size: 0.8125rem;
  color: var(--color-text-sub);
  max-width: 260px;
  line-height: 1.4;
}

.concurrency-badge {
  font-size: 0.75rem;
  background-color: #f1f5f9;
  color: #334155;
  padding: 0.125rem 0.5rem;
  border-radius: 9999px;
  font-weight: 500;
}

.time-text {
  font-size: 0.75rem;
  color: var(--color-text-muted);
}

.actions-group {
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

/* Modal styling */
.modal-backdrop {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background-color: rgba(15, 23, 42, 0.5);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 1000;
  padding: 1rem;
}

.client-dialog {
  background-color: #ffffff;
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lg);
  width: 100%;
  max-width: 540px;
  overflow: hidden;
  outline: none;
}

.modal-header {
  padding: 1.25rem 1.5rem 0.75rem;
  display: flex;
  justify-content: space-between;
  align-items: center;
  border-bottom: 1px solid var(--color-border);
}

.modal-title {
  font-size: 1.125rem;
  font-weight: 600;
  color: var(--color-text-main);
}

.close-btn {
  background: none;
  border: none;
  font-size: 1.125rem;
  color: var(--color-text-muted);
  cursor: pointer;
  padding: 0.25rem;
}

.modal-body {
  padding: 1.25rem 1.5rem;
}

.models-checkbox-list {
  max-height: 140px;
  overflow-y: auto;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  padding: 0.5rem 0.75rem;
  background-color: #f8fafc;
  display: flex;
  flex-direction: column;
  gap: 0.375rem;
}

.checkbox-item {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  font-size: 0.8125rem;
  cursor: pointer;
}

.checkbox-name {
  font-weight: 500;
  color: var(--color-text-main);
}

.checkbox-sub {
  color: var(--color-text-muted);
  font-size: 0.75rem;
}

.no-models-hint {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  padding: 0.25rem 0;
}

.grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 1rem;
}

@media (max-width: 480px) {
  .grid-2 {
    grid-template-columns: 1fr;
  }
}

.status-toggle-wrap {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  margin-top: 0.375rem;
}

.status-toggle-text {
  font-size: 0.875rem;
  color: var(--color-text-main);
}

.modal-footer {
  padding: 1rem 0 0;
  display: flex;
  justify-content: flex-end;
  gap: 0.75rem;
}

.switch {
  position: relative;
  display: inline-block;
  width: 44px;
  height: 24px;
  flex-shrink: 0;
}

.switch input {
  opacity: 0;
  width: 0;
  height: 0;
}

.slider {
  position: absolute;
  cursor: pointer;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background-color: #cbd5e1;
  transition: 0.2s;
  border-radius: 24px;
}

.slider:before {
  position: absolute;
  content: "";
  height: 18px;
  width: 18px;
  left: 3px;
  bottom: 3px;
  background-color: white;
  transition: 0.2s;
  border-radius: 50%;
}

input:checked + .slider {
  background-color: var(--color-primary);
}

input:checked + .slider:before {
  transform: translateX(20px);
}
</style>
