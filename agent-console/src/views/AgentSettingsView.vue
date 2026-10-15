<script setup lang="ts">
import { ref, computed, onMounted, watch, nextTick } from 'vue'
import {
  listAgents,
  getSqlAgentSettings,
  saveSqlAgentSetting
} from '@/api/agents'
import { listClients } from '@/api/clients'
import { listConnections } from '@/api/connections'
import type { AgentInfo, AgentSetting } from '@/types/agent'
import type { Client } from '@/types/client'
import type { Connection } from '@/types/connection'
import StatusBadge from '@/components/common/StatusBadge.vue'
import EmptyState from '@/components/common/EmptyState.vue'
import ErrorAlert from '@/components/common/ErrorAlert.vue'
import LoadingState from '@/components/common/LoadingState.vue'

const loading = ref(false)
const saving = ref(false)
const viewError = ref<unknown>(null)
const successMsg = ref('')

const agents = ref<AgentInfo[]>([])
const settings = ref<AgentSetting[]>([])
const clients = ref<Client[]>([])
const connections = ref<Connection[]>([])

// Form state for creating/updating a client-tenant setting
const selectedClientId = ref('')
const selectedTenantId = ref('')
const selectedModelId = ref('')
const settingEnabled = ref(true)
const currentVersion = ref<number | undefined>(undefined)

const sqlAgent = computed(() =>
  agents.value.find((a) => a.id === 'sql-interface')
)
const isSqlAgentAvailable = computed(() => sqlAgent.value?.available === true)

async function loadData() {
  loading.value = true
  viewError.value = null
  try {
    const [agentList, settingsList, clientList, connectionList] =
      await Promise.all([
        listAgents(),
        getSqlAgentSettings(),
        listClients(),
        listConnections()
      ])
    agents.value = agentList
    settings.value = settingsList
    clients.value = clientList
    connections.value = connectionList

    // Re-sync currentVersion if a client + tenant is currently selected
    if (selectedClientId.value && selectedTenantId.value) {
      const match = settingsList.find(
        (s) =>
          s.clientId === selectedClientId.value &&
          s.tenantId === selectedTenantId.value
      )
      if (match) {
        currentVersion.value = match.version
        settingEnabled.value = match.enabled
        selectedModelId.value = match.modelProfileId
      }
    }
  } catch (err) {
    viewError.value = err
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  loadData()
})

const selectedClient = computed(() => {
  return clients.value.find((c) => c.id === selectedClientId.value) || null
})

const availableTenants = computed(() => {
  return selectedClient.value ? selectedClient.value.tenantIds : []
})

// Qualified models rule:
// 1. in selectedClient.modelProfileIds
// 2. connection.enabled === true
// 3. connectionTest === 'passed' && outputTest === 'passed'
const qualifiedModels = computed(() => {
  if (!selectedClient.value) return []
  const authorizedIds = new Set(selectedClient.value.modelProfileIds)
  return connections.value.filter(
    (conn) =>
      authorizedIds.has(conn.id) &&
      conn.enabled &&
      conn.connectionTest === 'passed' &&
      conn.outputTest === 'passed'
  )
})

// Tenancy options: retains revoked existing settings for this client so they can be loaded and disabled
const tenantOptions = computed(() => {
  if (!selectedClient.value) return []
  const authorized = selectedClient.value.tenantIds || []
  const list: Array<{ id: string; label: string; revoked: boolean }> = authorized.map((t) => ({
    id: t,
    label: t,
    revoked: false
  }))

  const clientSettings = settings.value.filter((s) => s.clientId === selectedClientId.value)
  for (const s of clientSettings) {
    if (!authorized.includes(s.tenantId) && !list.some((item) => item.id === s.tenantId)) {
      list.push({
        id: s.tenantId,
        label: `${s.tenantId} (已撤权)`,
        revoked: true
      })
    }
  }

  if (selectedTenantId.value && !list.some((item) => item.id === selectedTenantId.value)) {
    list.push({
      id: selectedTenantId.value,
      label: `${selectedTenantId.value} (已撤权)`,
      revoked: true
    })
  }

  return list
})

// Model options: retains currently selected model even if revoked or deactivated with clear label
const modelOptions = computed(() => {
  const result: Array<{ id: string; label: string; isQualified: boolean }> = []
  const qualifiedIds = new Set(qualifiedModels.value.map((m) => m.id))

  for (const m of qualifiedModels.value) {
    result.push({
      id: m.id,
      label: `${m.name} - ${m.modelId} (${m.protocol})`,
      isQualified: true
    })
  }

  if (selectedModelId.value && !qualifiedIds.has(selectedModelId.value)) {
    const existingConn = connections.value.find((c) => c.id === selectedModelId.value)
    if (existingConn) {
      const issues: string[] = []
      if (selectedClient.value && !selectedClient.value.modelProfileIds.includes(existingConn.id)) {
        issues.push('已撤权')
      }
      if (!existingConn.enabled) {
        issues.push('连接已停用')
      }
      if (existingConn.connectionTest !== 'passed' || existingConn.outputTest !== 'passed') {
        issues.push('测试未通过')
      }
      const issueLabel = issues.length > 0 ? issues.join(' · ') : '不可用'
      result.unshift({
        id: existingConn.id,
        label: `⚠️ ${existingConn.name} - ${existingConn.modelId} (${issueLabel})`,
        isQualified: false
      })
    } else {
      result.unshift({
        id: selectedModelId.value,
        label: `⚠️ ${selectedModelId.value} (原模型连接不存在)`,
        isQualified: false
      })
    }
  }

  return result
})

const isTenantAuthorized = computed(() =>
  availableTenants.value.includes(selectedTenantId.value)
)

const isExistingSettingTenant = computed(() =>
  settings.value.some(
    (s) => s.clientId === selectedClientId.value && s.tenantId === selectedTenantId.value
  )
)

const isModelQualified = computed(() =>
  qualifiedModels.value.some((m) => m.id === selectedModelId.value)
)

const canSubmit = computed(() => {
  if (saving.value) return false
  if (!selectedClientId.value || !selectedTenantId.value || !selectedModelId.value) return false
  if (!isTenantAuthorized.value && !isExistingSettingTenant.value) return false
  if (settingEnabled.value) {
    return isTenantAuthorized.value && isModelQualified.value
  }
  return true
})

// When switching client: strictly clear tenant, model, version!
watch(selectedClientId, () => {
  selectedTenantId.value = ''
  selectedModelId.value = ''
  currentVersion.value = undefined
  settingEnabled.value = true
})

// When tenant changes: sync existing setting for (client, tenant)
watch(selectedTenantId, (newTenant) => {
  if (!selectedClientId.value || !newTenant) {
    selectedModelId.value = ''
    settingEnabled.value = true
    currentVersion.value = undefined
    return
  }

  // Double check tenant belongs to client OR exists in an already saved setting for this client
  const isExisting = settings.value.some(
    (s) => s.clientId === selectedClientId.value && s.tenantId === newTenant
  )
  if (!availableTenants.value.includes(newTenant) && !isExisting) {
    selectedTenantId.value = ''
    selectedModelId.value = ''
    settingEnabled.value = true
    currentVersion.value = undefined
    return
  }

  const existing = settings.value.find(
    (s) =>
      s.clientId === selectedClientId.value &&
      s.tenantId === newTenant
  )

  if (existing) {
    selectedModelId.value = existing.modelProfileId
    settingEnabled.value = existing.enabled
    currentVersion.value = existing.version
  } else {
    selectedModelId.value = ''
    settingEnabled.value = true
    currentVersion.value = undefined
  }
})

let loadSeq = 0

async function loadSettingForEdit(setting: AgentSetting) {
  if (saving.value) return
  const thisSeq = ++loadSeq

  selectedClientId.value = setting.clientId
  await nextTick()
  if (thisSeq !== loadSeq || saving.value) return

  selectedTenantId.value = setting.tenantId
  selectedModelId.value = setting.modelProfileId
  settingEnabled.value = setting.enabled
  currentVersion.value = setting.version

  if (typeof window !== 'undefined' && typeof window.scrollTo === 'function') {
    window.scrollTo({ top: 0, behavior: 'smooth' })
  }
}

async function handleSaveSetting() {
  if (saving.value) return
  viewError.value = null
  successMsg.value = ''

  if (!selectedClientId.value) {
    viewError.value = new Error('请选择接入系统 (Client)')
    return
  }
  if (!selectedTenantId.value || (!isTenantAuthorized.value && !isExistingSettingTenant.value)) {
    viewError.value = new Error('请选择有效的租户 (Tenant)')
    return
  }
  if (!selectedModelId.value) {
    viewError.value = new Error('请选择模型连接')
    return
  }

  // Backend Catalog.java line 132: Only when enabled=true do we enforce authorization and qualified model.
  // When enabled=false, disabling is allowed even if tenant or model has been de-authorized.
  if (settingEnabled.value) {
    if (!isTenantAuthorized.value) {
      viewError.value = new Error('启用状态下请选择该接入系统下获授权的租户 (Tenant)')
      return
    }
    if (!isModelQualified.value) {
      viewError.value = new Error('启用状态下请选择获授权且双项测试均通过的已启用模型')
      return
    }
  }

  const submitClientId = selectedClientId.value
  const submitTenantId = selectedTenantId.value
  const submitModelId = selectedModelId.value
  const submitEnabled = settingEnabled.value
  const sendVersion = currentVersion.value !== undefined ? currentVersion.value : 0

  saving.value = true
  try {
    const saved = await saveSqlAgentSetting({
      clientId: submitClientId,
      tenantId: submitTenantId,
      modelProfileId: submitModelId,
      enabled: submitEnabled,
      version: sendVersion
    })

    // Update local settings list
    const idx = settings.value.findIndex(
      (s) => s.clientId === saved.clientId && s.tenantId === saved.tenantId
    )
    if (idx !== -1) {
      settings.value[idx] = saved
    } else {
      settings.value.push(saved)
    }

    // Bind submitted client + tenant before updating current form
    if (selectedClientId.value === submitClientId && selectedTenantId.value === submitTenantId) {
      currentVersion.value = saved.version
      settingEnabled.value = saved.enabled
    }

    successMsg.value = `SQL Agent 租户模型配置已成功保存 (v${saved.version})`

    // Reload settings list in background without resetting active form
    const refreshed = await getSqlAgentSettings()
    settings.value = refreshed
    if (selectedClientId.value === submitClientId && selectedTenantId.value === submitTenantId) {
      const match = refreshed.find(
        (s) => s.clientId === submitClientId && s.tenantId === submitTenantId
      )
      if (match) {
        currentVersion.value = match.version
      }
    }
  } catch (err) {
    viewError.value = err
  } finally {
    saving.value = false
  }
}

function getClientName(clientId: string): string {
  const c = clients.value.find((item) => item.id === clientId)
  return c ? c.name : clientId
}

function getModelName(modelId: string): string {
  const m = connections.value.find((item) => item.id === modelId)
  return m ? `${m.name} (${m.modelId})` : modelId
}
</script>

<template>
  <div class="agent-settings-view">
    <!-- Header -->
    <div class="page-header">
      <div class="breadcrumb">系统管理 / Agent 配置</div>
      <h1 class="page-title">Agent 配置</h1>
      <p class="page-subtitle">
        为具体接入系统与租户绑定已测试且启用的模型连接，提供隔离的生成服务。
      </p>
    </div>

    <ErrorAlert
      v-if="viewError"
      :error="viewError"
      @dismiss="viewError = null"
    />

    <div v-if="successMsg" class="success-alert" role="status">
      <span>✓ {{ successMsg }}</span>
      <button
        type="button"
        class="dismiss-btn"
        aria-label="关闭提示"
        @click="successMsg = ''"
      >
        ✕
      </button>
    </div>

    <!-- Agent Capabilities Status Card -->
    <div class="agents-overview grid-2">
      <div class="card capability-card active-capability">
        <div class="cap-header">
          <div :class="isSqlAgentAvailable ? 'cap-badge-available' : 'cap-badge-unavailable'">
            {{ isSqlAgentAvailable ? '可配置' : '未就绪 / 不可用' }}
          </div>
          <h3 class="cap-title">SQL 接口 Agent</h3>
        </div>
        <p class="cap-desc">
          基于结构快照与业务描述，生成只读 SQL、中立参数及响应契约草稿。
        </p>
        <div class="cap-meta">
          <span>Agent ID: <code>sql-interface</code></span>
          <span>合同版本: <code>{{ sqlAgent?.contractVersion || 'sql.generate.v1' }}</code></span>
        </div>
      </div>

      <div class="card capability-card inactive-capability">
        <div class="cap-header">
          <div class="cap-badge-unavailable">未接入</div>
          <h3 class="cap-title">灵页 Vue Agent</h3>
        </div>
        <p class="cap-desc">
          灵页前端页面与 Vue 组件生成 Agent。第二阶段启动后接入，当前阶段暂不开放。
        </p>
        <div class="cap-meta">
          <span>状态: 隔离预留中，不可激活或配置</span>
        </div>
      </div>
    </div>

    <!-- Configuration Form Card -->
    <div class="card form-card">
      <div class="card-header">
        <h3 class="card-title">SQL 接口 Agent 模型绑定</h3>
        <p class="card-subtitle">
          配置接入系统与租户的专属模型连接。禁止全局未限定范围的默认配置。
        </p>
      </div>

      <LoadingState v-if="loading" text="正在加载配置信息..." />

      <form v-else class="setting-form" @submit.prevent="handleSaveSetting">
        <div class="grid-3">
          <!-- Step 1: Client -->
          <div class="form-group">
            <label class="form-label required" for="setting-client">1. 选择接入系统 (Client)</label>
            <select
              id="setting-client"
              v-model="selectedClientId"
              class="form-select"
              required
              :disabled="saving"
            >
              <option value="" disabled>请选择接入系统</option>
              <option
                v-for="c in clients"
                :key="c.id"
                :value="c.id"
              >
                {{ c.name }} ({{ c.id }})
              </option>
            </select>
            <p v-if="clients.length === 0" class="form-hint warning-text">
              暂无可用接入系统，请先在「接入系统」中创建。
            </p>
          </div>

          <!-- Step 2: Tenant -->
          <div class="form-group">
            <label class="form-label required" for="setting-tenant">2. 选择租户 (Tenant)</label>
            <select
              id="setting-tenant"
              v-model="selectedTenantId"
              class="form-select"
              :disabled="!selectedClientId || tenantOptions.length === 0 || saving"
              required
            >
              <option value="" disabled>
                {{ selectedClientId ? '请选择租户' : '请先选择接入系统' }}
              </option>
              <option
                v-for="t in tenantOptions"
                :key="t.id"
                :value="t.id"
              >
                {{ t.label }}
              </option>
            </select>
            <p v-if="selectedClient && tenantOptions.length === 0" class="form-hint warning-text">
              该接入系统尚未配置授权租户，请先在「接入系统」中添加。
            </p>
          </div>

          <!-- Step 3: Model Connection -->
          <div class="form-group">
            <label class="form-label required" for="setting-model">3. 绑定模型连接</label>
            <select
              id="setting-model"
              v-model="selectedModelId"
              class="form-select"
              :disabled="!selectedTenantId || modelOptions.length === 0 || saving"
              required
            >
              <option value="" disabled>
                {{
                  !selectedTenantId
                    ? '请先选择接入系统与租户'
                    : modelOptions.length === 0
                    ? '无可用的候选模型'
                    : '请选择模型连接'
                }}
              </option>
              <option
                v-for="m in modelOptions"
                :key="m.id"
                :value="m.id"
              >
                {{ m.label }}
              </option>
            </select>
          </div>
        </div>

        <!-- Qualified Model Alert -->
        <div
          v-if="selectedClient && selectedTenantId && (!isModelQualified || !isTenantAuthorized) && settingEnabled"
          class="alert-box warning-box"
        >
          <div class="alert-title">⚠️ 当前选择不可用于启用状态</div>
          <div class="alert-body">
            接入系统 <strong>{{ selectedClient.name }}</strong> 的启用配置必须同时满足：
            <ol class="rule-list">
              <li>租户属于该接入系统的当前授权列表；</li>
              <li>模型已在接入系统中勾选授权（当前已授权 {{ selectedClient.modelProfileIds.length }} 个）；</li>
              <li>模型连接本身已启用（<code>enabled: true</code>）；</li>
              <li><strong>服务连接测试</strong>与<strong>结构化输出测试</strong>均已通过（<code>passed</code>）。</li>
            </ol>
            如需停用原配置，关闭下方「启用」开关后即可直接保存。
          </div>
        </div>

        <div class="form-footer-row">
          <div class="enable-switch-wrap">
            <label class="switch">
              <input
                v-model="settingEnabled"
                type="checkbox"
                :disabled="saving"
              />
              <span class="slider" />
            </label>
            <span class="switch-label">启用此租户的 SQL Agent 生成能力</span>
            <span v-if="currentVersion !== undefined" class="version-tag">
              当前配置版本: v{{ currentVersion }}
            </span>
          </div>

          <button
            type="submit"
            class="btn btn-primary"
            :disabled="!canSubmit"
          >
            {{ saving ? '保存中...' : '保存配置' }}
          </button>
        </div>
      </form>
    </div>

    <!-- Existing Bindings Table Card -->
    <div class="card table-card">
      <div class="card-header">
        <h3 class="card-title">已配置的租户模型绑定</h3>
        <p class="card-subtitle">当前已生效的 Client + Tenant 与模型连接映射关系。</p>
      </div>

      <div v-if="settings.length > 0" class="table-container">
        <table class="data-table">
          <thead>
            <tr>
              <th>接入系统 (Client)</th>
              <th>租户 (Tenant ID)</th>
              <th>绑定模型</th>
              <th>状态</th>
              <th>版本</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="s in settings"
              :key="`${s.clientId}-${s.tenantId}`"
            >
              <td>
                <strong>{{ getClientName(s.clientId) }}</strong>
                <div class="id-muted">{{ s.clientId }}</div>
              </td>
              <td>
                <span class="tenant-badge">{{ s.tenantId }}</span>
              </td>
              <td>
                {{ getModelName(s.modelProfileId) }}
              </td>
              <td>
                <StatusBadge :status="s.enabled" type="enabled" />
              </td>
              <td>v{{ s.version }}</td>
              <td style="text-align: right">
                <button
                  type="button"
                  class="btn btn-link"
                  :disabled="saving"
                  @click="loadSettingForEdit(s)"
                >
                  载入编辑
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <EmptyState
        v-else-if="!loading"
        title="暂无绑定的租户模型配置"
        description="请在上方表单中选择接入系统、租户及已验证的模型连接完成绑定。"
      />
    </div>
  </div>
</template>

<style scoped>
.agent-settings-view {
  padding: 1.5rem 2rem;
  max-width: 1200px;
  margin: 0 auto;
}

@media (max-width: 480px) {
  .agent-settings-view {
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

.success-alert {
  background-color: var(--color-success-bg);
  border: 1px solid #bbf7d0;
  color: var(--color-success);
  font-size: 0.875rem;
  font-weight: 500;
  padding: 0.75rem 1rem;
  border-radius: var(--radius-md);
  margin-bottom: 1.25rem;
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.dismiss-btn {
  background: none;
  border: none;
  color: var(--color-success);
  cursor: pointer;
  padding: 0.25rem;
  font-size: 0.875rem;
}

.agents-overview {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 1.25rem;
  margin-bottom: 1.5rem;
}

@media (max-width: 640px) {
  .agents-overview {
    grid-template-columns: 1fr;
  }
}

.capability-card {
  padding: 1.25rem;
}

.active-capability {
  border-top: 3px solid var(--color-primary);
}

.inactive-capability {
  background-color: #fafbfc;
  opacity: 0.75;
}

.cap-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 0.5rem;
}

.cap-title {
  font-size: 1rem;
  font-weight: 600;
  color: var(--color-text-main);
}

.cap-badge-available {
  font-size: 0.6875rem;
  background-color: var(--color-success-bg);
  color: var(--color-success);
  padding: 0.1rem 0.4rem;
  border-radius: 9999px;
  font-weight: 600;
}

.cap-badge-unavailable {
  font-size: 0.6875rem;
  background-color: #f1f5f9;
  color: #64748b;
  padding: 0.1rem 0.4rem;
  border-radius: 9999px;
  font-weight: 600;
}

.cap-desc {
  font-size: 0.8125rem;
  color: var(--color-text-sub);
  margin-bottom: 0.75rem;
  line-height: 1.4;
}

.cap-meta {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  display: flex;
  flex-direction: column;
  gap: 0.2rem;
}

.cap-meta code {
  font-family: monospace;
  background-color: #f1f5f9;
  padding: 0.05rem 0.25rem;
  border-radius: 2px;
}

.form-card, .table-card {
  margin-bottom: 1.5rem;
}

.card-header {
  margin-bottom: 1.25rem;
}

.card-title {
  font-size: 1.0625rem;
  font-weight: 600;
  color: var(--color-text-main);
}

.card-subtitle {
  font-size: 0.8125rem;
  color: var(--color-text-muted);
  margin-top: 0.25rem;
}

.grid-3 {
  display: grid;
  grid-template-columns: 1fr 1fr 1fr;
  gap: 1rem;
}

@media (max-width: 768px) {
  .grid-3 {
    grid-template-columns: 1fr;
  }
}

.warning-text {
  color: var(--color-warning);
}

.alert-box {
  border-radius: var(--radius-md);
  padding: 0.875rem 1rem;
  margin-bottom: 1.25rem;
  font-size: 0.8125rem;
}

.warning-box {
  background-color: var(--color-warning-bg);
  border: 1px solid #fed7aa;
  color: #9a3412;
}

.alert-title {
  font-weight: 600;
  margin-bottom: 0.375rem;
}

.rule-list {
  margin: 0.5rem 0 0 1.25rem;
  line-height: 1.5;
}

.form-footer-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding-top: 1rem;
  border-top: 1px solid #f1f5f9;
  flex-wrap: wrap;
  gap: 0.75rem;
}

.enable-switch-wrap {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  flex-wrap: wrap;
}

.switch-label {
  font-size: 0.875rem;
  color: var(--color-text-main);
}

.version-tag {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  background-color: #f1f5f9;
  padding: 0.1rem 0.4rem;
  border-radius: 4px;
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

.id-muted {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  font-family: monospace;
}

.tenant-badge {
  background-color: #f1f5f9;
  padding: 0.125rem 0.5rem;
  border-radius: 4px;
  font-family: monospace;
  font-size: 0.8125rem;
}
</style>
