<script setup lang="ts">
import { ref, computed, onMounted, onServerPrefetch } from 'vue'
import {
  getSession,
  listModelConnections,
  createModelConnection,
  updateModelConnection,
  deleteModelConnection,
  listAdminClients,
  listAgents,
  getSqlAgentSettings,
  saveSqlAgentSetting,
  type Connection,
  type ConnectionFormData,
  type AdminClient,
  type AgentInfo,
  type AgentSetting,
} from '../api/admin'
import ConnectionDrawer from '../components/admin/ConnectionDrawer.vue'
import {
  Cpu,
  Plus,
  RefreshCw,
  Search,
  CheckCircle2,
  AlertTriangle,
  ShieldAlert,
  Loader2,
  Trash2,
  Edit2,
  Bot,
  Layers,
  Save,
} from 'lucide-vue-next'

const loading = ref(true)
const error = ref<string | null>(null)
const connections = ref<Connection[]>([])
const clients = ref<AdminClient[]>([])
const agents = ref<AgentInfo[]>([])
const settings = ref<AgentSetting[]>([])
const searchQuery = ref('')

// 抽屉状态
const drawerOpen = ref(false)
const drawerGeneration = ref(0)
const editingConnection = ref<Connection | null>(null)
const drawerSaving = ref(false)
const drawerSaveError = ref<string | null>(null)
const drawerSaveSuccessMsg = ref('')
const drawerSaveSuccessVersion = ref<number | undefined>(undefined)

// SQL Agent 绑定表单状态
const selectedClientId = ref('')
const selectedTenantId = ref('')
const selectedModelProfileId = ref('')
const bindingEnabled = ref(true)
const bindingSaving = ref(false)
const bindingMsg = ref<{ type: 'success' | 'error'; text: string } | null>(null)

async function loadData() {
  loading.value = true
  error.value = null
  try {
    await getSession()
    const [connList, clientList, agentList, settingList] = await Promise.all([
      listModelConnections(),
      listAdminClients(),
      listAgents(),
      getSqlAgentSettings(),
    ])
    connections.value = connList
    clients.value = clientList
    agents.value = agentList
    settings.value = settingList

    // 默认选中第一个 client 和 tenant
    if (clientList.length > 0 && !selectedClientId.value) {
      selectedClientId.value = clientList[0].id
      if (clientList[0].tenantIds && clientList[0].tenantIds.length > 0) {
        selectedTenantId.value = clientList[0].tenantIds[0]
      }
    }
    syncBindingForm()
  } catch (err: any) {
    const status = err?.status
    const msg = err?.message || '加载模型管理数据失败'
    if (status === 401 || status === 503) {
      error.value = `服务不可用: ${msg}`
    } else {
      error.value = msg
    }
  } finally {
    loading.value = false
  }
}

function syncBindingForm() {
  if (!selectedClientId.value || !selectedTenantId.value) return
  const current = settings.value.find(
    (s) => s.clientId === selectedClientId.value && s.tenantId === selectedTenantId.value
  )
  if (current) {
    selectedModelProfileId.value = current.modelProfileId
    bindingEnabled.value = current.enabled
  } else {
    selectedModelProfileId.value = ''
    bindingEnabled.value = true
  }
}

function onClientChange() {
  const client = clients.value.find((c) => c.id === selectedClientId.value)
  if (client && client.tenantIds && client.tenantIds.length > 0) {
    selectedTenantId.value = client.tenantIds[0]
  } else {
    selectedTenantId.value = ''
  }
  syncBindingForm()
}

const currentClient = computed(() => clients.value.find((c) => c.id === selectedClientId.value) || null)

const availableTenants = computed(() => currentClient.value?.tenantIds || [])

const qualifiedModels = computed(() => {
  if (!currentClient.value) return []
  const authorizedIds = new Set(currentClient.value.modelProfileIds || [])
  return connections.value.filter(
    (conn) =>
      authorizedIds.has(conn.id) &&
      conn.enabled &&
      conn.connectionTest === 'passed' &&
      conn.outputTest === 'passed'
  )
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
  drawerGeneration.value++
  editingConnection.value = null
  drawerSaveError.value = null
  drawerSaveSuccessMsg.value = ''
  drawerSaveSuccessVersion.value = undefined
  drawerOpen.value = true
}

function openEditDrawer(conn: Connection) {
  drawerGeneration.value++
  editingConnection.value = conn
  drawerSaveError.value = null
  drawerSaveSuccessMsg.value = ''
  drawerSaveSuccessVersion.value = undefined
  drawerOpen.value = true
}

function closeDrawer() {
  drawerGeneration.value++
  drawerOpen.value = false
  editingConnection.value = null
  drawerSaveError.value = null
  drawerSaveSuccessMsg.value = ''
  drawerSaveSuccessVersion.value = undefined
}

async function handleSaveConnection(data: ConnectionFormData) {
  if (drawerSaving.value) return
  drawerSaving.value = true
  drawerSaveError.value = null
  drawerSaveSuccessMsg.value = ''
  drawerSaveSuccessVersion.value = undefined

  const currentGen = drawerGeneration.value
  const targetId = data.id

  try {
    let saved: Connection
    if (targetId) {
      saved = await updateModelConnection(targetId, data)
    } else {
      saved = await createModelConnection(data)
    }

    // 抽屉代次保护：只有代次仍一致且抽屉开启时才更新当前抽屉
    if (drawerOpen.value && drawerGeneration.value === currentGen) {
      editingConnection.value = saved
      drawerSaveSuccessVersion.value = saved.version
      drawerSaveSuccessMsg.value = '配置已保存。请完成两项测试后再开启启用。'
    }
    await loadData()
  } catch (err: any) {
    if (drawerOpen.value && drawerGeneration.value === currentGen) {
      drawerSaveError.value = err?.message || '保存模型连接失败'
    }
  } finally {
    drawerSaving.value = false
  }
}

function handleConnectionUpdated(updated: Connection) {
  if (drawerOpen.value && editingConnection.value?.id === updated.id) {
    editingConnection.value = updated
  }
  const idx = connections.value.findIndex((c) => c.id === updated.id)
  if (idx !== -1) {
    connections.value[idx] = updated
  }
}

async function handleDeleteConnection(conn: Connection) {
  const ok = confirm(`确定要删除模型连接 "${conn.name}" 吗？`)
  if (!ok) return

  try {
    await deleteModelConnection(conn.id, conn.version)
    await loadData()
  } catch (err: any) {
    alert(`删除失败: ${err?.message || '该模型已被设为默认或正在被接入客户端使用'}`)
  }
}

async function handleSaveBinding() {
  if (!selectedClientId.value || !selectedTenantId.value || !selectedModelProfileId.value) {
    bindingMsg.value = { type: 'error', text: '请完整选择接入系统、租户与要绑定的模型连接' }
    return
  }

  bindingSaving.value = true
  bindingMsg.value = null

  try {
    const existing = settings.value.find(
      (s) => s.clientId === selectedClientId.value && s.tenantId === selectedTenantId.value
    )
    const saved = await saveSqlAgentSetting({
      clientId: selectedClientId.value,
      tenantId: selectedTenantId.value,
      modelProfileId: selectedModelProfileId.value,
      enabled: bindingEnabled.value,
      version: existing?.version,
    })
    bindingMsg.value = { type: 'success', text: 'SQL Agent 默认模型绑定已成功更新' }
    await loadData()
  } catch (err: any) {
    bindingMsg.value = { type: 'error', text: `保存绑定失败: ${err?.message || '仅接受已测试且启用的合格模型'}` }
  } finally {
    bindingSaving.value = false
  }
}

onMounted(() => {
  loadData()
})

onServerPrefetch(loadData)

defineExpose({
  openCreateDrawer,
  openEditDrawer,
  closeDrawer,
  handleSaveConnection,
  drawerOpen,
  drawerGeneration,
  editingConnection,
  drawerSaving,
  drawerSaveSuccessVersion,
})
</script>

<template>
  <div class="model-services-view">
    <!-- 顶部面包屑与页头 -->
    <div class="page-header">
      <div class="breadcrumb">系统管理 / 模型管理</div>
      <div class="header-main">
        <div class="title-with-icon">
          <Cpu :size="24" class="title-icon" />
          <h1 class="page-title">模型管理</h1>
        </div>
        <div class="header-actions">
          <button type="button" class="btn secondary" :disabled="loading" @click="loadData">
            <RefreshCw :size="14" :class="{ spinning: loading }" />
            <span>刷新</span>
          </button>
          <button type="button" class="btn primary" @click="openCreateDrawer">
            <Plus :size="14" />
            <span>新增连接</span>
          </button>
        </div>
      </div>
      <p class="page-subtitle">
        连接并统一管理大语言模型连接（OpenAI、DeepSeek、自建网关），支持为不同接入系统与租户细粒度绑定 SQL Agent 生成模型。
      </p>
    </div>

    <!-- 错误状态（401 / 503）：友好展示未就绪提示和重试，绝不提供登录页表单 -->
    <div v-if="error" class="alert-box error" role="alert">
      <ShieldAlert :size="20" class="alert-icon" />
      <div class="alert-body">
        <div class="alert-title">服务不可用或未启用单用户免登录</div>
        <div class="alert-msg">{{ error }}</div>
      </div>
      <button type="button" class="btn retry-btn" @click="loadData">
        <RefreshCw :size="13" /> 重试
      </button>
    </div>

    <!-- 加载中状态 -->
    <div v-else-if="loading" class="state-box loading-box">
      <Loader2 :size="28" class="spinning loader-icon" />
      <span>正在加载模型连接列表...</span>
    </div>

    <div v-else class="content-sections">
      <!-- 搜索过滤栏 -->
      <div class="filter-bar">
        <div class="search-box">
          <Search :size="14" class="search-icon" />
          <input
            v-model="searchQuery"
            type="search"
            class="search-input"
            placeholder="搜索连接名称、模型 ID 或地址"
          />
        </div>
        <div class="count-tag">共 {{ connections.length }} 个模型连接</div>
      </div>

      <!-- 模型连接表格 -->
      <div class="card table-card">
        <table class="data-table">
          <thead>
            <tr>
              <th>连接名称 / 模型 ID</th>
              <th>协议</th>
              <th>连接测试</th>
              <th>输出测试</th>
              <th>启用状态</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="conn in filteredConnections" :key="conn.id">
              <td>
                <div class="conn-name-block">
                  <span class="conn-name">{{ conn.name }}</span>
                  <span class="conn-model-id">{{ conn.modelId }}</span>
                </div>
              </td>
              <td>
                <span class="protocol-pill">
                  {{ conn.protocol === 'chat_completions' ? 'Chat Completions' : 'Responses' }}
                </span>
              </td>
              <td>
                <span class="test-pill" :class="conn.connectionTest">
                  {{ conn.connectionTest === 'passed' ? '已通过' : conn.connectionTest === 'failed' ? '失败' : '未测试' }}
                </span>
              </td>
              <td>
                <span class="test-pill" :class="conn.outputTest">
                  {{ conn.outputTest === 'passed' ? '已通过' : conn.outputTest === 'failed' ? '失败' : '未测试' }}
                </span>
              </td>
              <td>
                <span class="status-pill" :class="{ enabled: conn.enabled }">
                  {{ conn.enabled ? '已启用' : '已停用' }}
                </span>
              </td>
              <td style="text-align: right">
                <div class="row-actions">
                  <button type="button" class="btn-link" @click="openEditDrawer(conn)">
                    <Edit2 :size="13" /> 编辑
                  </button>
                  <button type="button" class="btn-link danger" @click="handleDeleteConnection(conn)">
                    <Trash2 :size="13" /> 删除
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="filteredConnections.length === 0">
              <td colspan="6" class="empty-cell">
                {{ connections.length === 0 ? '暂无模型连接，请点击右上角「新增连接」配置首个模型。' : '未找到匹配的模型连接' }}
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- SQL Agent 默认模型绑定区域 -->
      <div class="card binding-card">
        <div class="card-header">
          <div class="card-title-group">
            <Bot :size="18" class="card-icon" />
            <h3 class="card-title">SQL 接口 Agent 模型绑定</h3>
          </div>
          <span class="card-badge">作用域绑定</span>
        </div>
        <p class="card-desc">
          SQL Agent 根据<strong>接入系统（Client）</strong>与<strong>租户（Tenant）</strong>独立绑定与授权，不设无作用域的全局默认。测试通过且启用的连接才可生效。
        </p>

        <div v-if="bindingMsg" class="binding-alert" :class="bindingMsg.type">
          {{ bindingMsg.text }}
        </div>

        <div class="binding-form-row">
          <div class="form-col">
            <label class="binding-label">接入系统 (Client)</label>
            <select v-model="selectedClientId" class="input" @change="onClientChange">
              <option v-for="c in clients" :key="c.id" :value="c.id">
                {{ c.name }} ({{ c.id }})
              </option>
            </select>
          </div>

          <div class="form-col">
            <label class="binding-label">租户 (Tenant)</label>
            <select v-model="selectedTenantId" class="input" @change="syncBindingForm">
              <option v-for="t in availableTenants" :key="t" :value="t">
                {{ t }}
              </option>
            </select>
          </div>

          <div class="form-col form-col-wide">
            <label class="binding-label">绑定模型连接 (合格且已测试)</label>
            <select v-model="selectedModelProfileId" class="input">
              <option value="" disabled>-- 请选择合格的模型连接 --</option>
              <option v-for="m in qualifiedModels" :key="m.id" :value="m.id">
                {{ m.name }} · {{ m.modelId }} ({{ m.protocol }})
              </option>
            </select>
          </div>

          <div class="form-col form-col-action">
            <label class="binding-label">状态</label>
            <label class="checkbox-inline">
              <input v-model="bindingEnabled" type="checkbox" />
              <span>启用</span>
            </label>
          </div>

          <div class="form-col form-col-btn">
            <button
              type="button"
              class="btn primary"
              :disabled="bindingSaving || !selectedClientId || !selectedTenantId || !selectedModelProfileId"
              @click="handleSaveBinding"
            >
              <Save :size="14" />
              <span>{{ bindingSaving ? '保存中...' : '保存绑定' }}</span>
            </button>
          </div>
        </div>

        <!-- 当前绑定的明细表格 -->
        <div v-if="settings.length > 0" class="sub-table-wrapper">
          <div class="sub-title">当前已生效的 Agent 设置：</div>
          <table class="sub-table">
            <thead>
              <tr>
                <th>接入系统 (Client)</th>
                <th>租户 (Tenant)</th>
                <th>模型连接 ID</th>
                <th>状态</th>
                <th>版本</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="s in settings" :key="`${s.clientId}-${s.tenantId}`">
                <td>{{ s.clientId }}</td>
                <td>{{ s.tenantId }}</td>
                <td><code>{{ s.modelProfileId }}</code></td>
                <td>
                  <span class="status-pill" :class="{ enabled: s.enabled }">
                    {{ s.enabled ? '已启用' : '已停用' }}
                  </span>
                </td>
                <td>v{{ s.version }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <!-- 编辑抽屉 -->
    <ConnectionDrawer
      :key="drawerGeneration"
      :open="drawerOpen"
      :connection="editingConnection"
      :saving="drawerSaving"
      :save-error="drawerSaveError"
      :save-success-msg="drawerSaveSuccessMsg"
      :save-success-version="drawerSaveSuccessVersion"
      @close="closeDrawer"
      @save="handleSaveConnection"
      @updated="handleConnectionUpdated"
      @clear-error="drawerSaveError = null"
    />
  </div>
</template>

<style scoped>
.model-services-view {
  max-width: 1080px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.page-header {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.breadcrumb {
  font-size: 12px;
  color: var(--muted);
}
.header-main {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.title-with-icon {
  display: flex;
  align-items: center;
  gap: 8px;
}
.title-icon {
  color: var(--blue);
}
.page-title {
  margin: 0;
  font-size: 20px;
  font-weight: 650;
  color: var(--title);
}
.page-subtitle {
  margin: 0;
  font-size: 13px;
  color: var(--muted);
  line-height: 1.5;
}
.header-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}
.content-sections {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.search-box {
  display: flex;
  align-items: center;
  gap: 8px;
  background: #fff;
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 6px 12px;
  width: 320px;
}
.search-icon {
  color: var(--muted);
}
.search-input {
  border: 0;
  outline: none;
  background: transparent;
  width: 100%;
  font-size: 13px;
}
.count-tag {
  font-size: 12px;
  color: var(--muted);
}
.card {
  background: #fff;
  border: 1px solid var(--line);
  border-radius: 8px;
  overflow: hidden;
}
.table-card {
  overflow-x: auto;
}
.data-table {
  width: 100%;
  border-collapse: collapse;
  text-align: left;
  font-size: 13px;
}
.data-table th {
  background: #f8fafc;
  padding: 10px 16px;
  font-weight: 600;
  color: #475569;
  border-bottom: 1px solid var(--line);
}
.data-table td {
  padding: 12px 16px;
  border-bottom: 1px solid var(--line);
  color: var(--ink);
}
.conn-name-block {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.conn-name {
  font-weight: 600;
  color: #1e293b;
}
.conn-model-id {
  font-size: 11px;
  color: var(--muted);
  font-family: monospace;
}
.protocol-pill {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 10px;
  background: #f1f5f9;
  color: #475569;
}
.test-pill {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 10px;
  background: #f1f5f9;
  color: #64748b;
}
.test-pill.passed {
  background: var(--ok-bg);
  color: var(--ok);
}
.test-pill.failed {
  background: var(--danger-bg);
  color: var(--danger);
}
.status-pill {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 10px;
  background: #f1f5f9;
  color: #94a3b8;
}
.status-pill.enabled {
  background: var(--ok-bg);
  color: var(--ok);
}
.row-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 12px;
}
.btn-link {
  border: 0;
  background: transparent;
  color: var(--blue);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  padding: 2px 4px;
}
.btn-link.danger {
  color: var(--danger);
}
.btn-link:hover {
  text-decoration: underline;
}
.empty-cell {
  text-align: center;
  color: var(--muted);
  padding: 32px 16px;
}
.binding-card {
  padding: 16px 20px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.card-title-group {
  display: flex;
  align-items: center;
  gap: 8px;
}
.card-icon {
  color: var(--blue);
}
.card-title {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  color: #1e293b;
}
.card-badge {
  font-size: 11px;
  background: var(--blue-soft);
  color: var(--blue);
  padding: 2px 8px;
  border-radius: 10px;
}
.card-desc {
  margin: 0;
  font-size: 12px;
  color: #64748b;
  line-height: 1.5;
}
.binding-alert {
  padding: 8px 12px;
  border-radius: 6px;
  font-size: 12px;
}
.binding-alert.success {
  background: var(--ok-bg);
  color: var(--ok);
  border: 1px solid #86efac;
}
.binding-alert.error {
  background: var(--danger-bg);
  color: var(--danger);
  border: 1px solid #fca5a5;
}
.binding-form-row {
  display: flex;
  align-items: flex-end;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px;
  background: #f8fafc;
  border-radius: 6px;
  border: 1px solid var(--line);
}
.form-col {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.form-col-wide {
  flex: 1;
  min-width: 220px;
}
.binding-label {
  font-size: 12px;
  font-weight: 550;
  color: #334155;
}
.checkbox-inline {
  display: flex;
  align-items: center;
  gap: 6px;
  height: 34px;
  font-size: 13px;
  cursor: pointer;
}
.input {
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 6px 10px;
  font-size: 13px;
  color: var(--ink);
  background: #fff;
  outline: none;
  height: 34px;
}
.input:focus {
  border-color: var(--blue);
}
.sub-table-wrapper {
  margin-top: 8px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.sub-title {
  font-size: 12px;
  font-weight: 600;
  color: #475569;
}
.sub-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
  border: 1px solid var(--line);
}
.sub-table th {
  background: #f1f5f9;
  padding: 6px 12px;
  text-align: left;
  border-bottom: 1px solid var(--line);
  color: #475569;
}
.sub-table td {
  padding: 6px 12px;
  border-bottom: 1px solid var(--line);
}
.btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  padding: 6px 14px;
  border-radius: 6px;
  border: 1px solid var(--line);
  background: #fff;
  color: var(--ink);
  cursor: pointer;
}
.btn.primary {
  background: var(--blue);
  color: #fff;
  border-color: var(--blue);
}
.btn.primary:hover:not(:disabled) {
  background: #0046ba;
}
.btn.secondary:hover {
  background: #f8fafc;
}
.btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
.spinning {
  animation: spin 1s linear infinite;
}
@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
.alert-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border-radius: 8px;
  border: 1px solid transparent;
}
.alert-box.error {
  background: var(--danger-bg);
  border-color: #fca5a5;
  color: var(--danger);
}
.alert-icon {
  flex-shrink: 0;
}
.alert-body {
  flex: 1;
}
.alert-title {
  font-weight: 600;
  font-size: 14px;
}
.alert-msg {
  font-size: 12px;
  margin-top: 2px;
  opacity: 0.9;
}
.retry-btn {
  background: #fff;
  color: var(--danger);
  border-color: #fca5a5;
  font-size: 12px;
  padding: 4px 10px;
}
.state-box {
  padding: 48px;
  text-align: center;
  background: #fff;
  border: 1px solid var(--line);
  border-radius: 8px;
  color: var(--muted);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}
</style>
