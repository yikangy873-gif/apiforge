<script setup lang="ts">
import { ref, reactive, computed, watch, toRef } from 'vue'
import type {
  Connection,
  ConnectionFormData,
  TestStatus
} from '@/types/connection'
import { testConnection, listConnections } from '@/api/connections'
import { useDialogFocus } from '@/utils/dialog'
import StatusBadge from '@/components/common/StatusBadge.vue'
import ErrorAlert from '@/components/common/ErrorAlert.vue'

const props = withDefaults(
  defineProps<{
    open: boolean
    connection: Connection | null
    saving?: boolean
    saveError?: unknown
    saveSuccessMsg?: string
    saveReceiptToken?: number
  }>(),
  {
    saving: false,
    saveError: undefined,
    saveSuccessMsg: '',
    saveReceiptToken: 0
  }
)

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'save', data: ConnectionFormData): void
  (e: 'updated', connection: Connection): void
  (e: 'clearError'): void
}>()

const dialogRef = ref<HTMLElement | null>(null)
const isEditing = computed(() => !!props.connection?.id)

// Advanced section toggle
const showAdvanced = ref(false)

// Test states
const testingConnection = ref(false)
const testingOutput = ref(false)
const connectionTestStatus = ref<TestStatus>('untested')
const outputTestStatus = ref<TestStatus>('untested')
const connectionTestMsg = ref('')
const outputTestMsg = ref('')
const connectionLatency = ref<number | null>(null)
const outputLatency = ref<number | null>(null)

// Local error state
const localError = ref<unknown>(null)

// Request sequence token for test concurrency & switch protection
let requestSeq = 0

// Form state
const form = reactive<ConnectionFormData>({
  id: undefined,
  name: '',
  protocol: 'chat_completions',
  baseUrl: '',
  modelId: '',
  authMode: 'bearer',
  apiKey: '',
  clearApiKey: false,
  outputMode: 'json_schema',
  timeoutSec: 45,
  maxOutputTokens: 8192,
  reasoningEffort: '',
  enabled: false,
  version: undefined
})

// Snapshot of test-affecting configuration fields
const savedConfigSnapshot = ref<string>('')
const configChangedBeforeSave = ref(false)
let lastHandledToken = 0
let lastHandledSuccessMsg = ''

function handleSaveSuccess() {
  // Clear apiKey and clearApiKey on save success (never echo and reset dirty state)
  form.apiKey = ''
  form.clearApiKey = false

  // If configuration changed during this save, clear old test messages and latency (matching backend reset)
  if (configChangedBeforeSave.value) {
    connectionTestMsg.value = ''
    outputTestMsg.value = ''
    connectionLatency.value = null
    outputLatency.value = null
    configChangedBeforeSave.value = false
  }

  // Sync latest connection data from props.connection
  if (props.connection) {
    form.id = props.connection.id
    form.name = props.connection.name
    form.protocol = props.connection.protocol
    form.baseUrl = props.connection.baseUrl
    form.modelId = props.connection.modelId
    form.authMode = props.connection.authMode
    form.outputMode = props.connection.outputMode
    form.timeoutSec = props.connection.timeoutSec
    form.maxOutputTokens = props.connection.maxOutputTokens
    form.reasoningEffort = props.connection.reasoningEffort
    form.enabled = props.connection.enabled
    form.version = props.connection.version
    connectionTestStatus.value = props.connection.connectionTest
    outputTestStatus.value = props.connection.outputTest
  }

  savedConfigSnapshot.value = getTestConfigString()
}

function getTestConfigString() {
  return JSON.stringify({
    protocol: form.protocol,
    baseUrl: form.baseUrl.trim(),
    modelId: form.modelId.trim(),
    authMode: form.authMode,
    outputMode: form.outputMode,
    timeoutSec: Number(form.timeoutSec) || 45,
    maxOutputTokens: Number(form.maxOutputTokens) || 8192,
    reasoningEffort: form.reasoningEffort
  })
}

function resetForm() {
  localError.value = null
  showAdvanced.value = false
  testingConnection.value = false
  testingOutput.value = false
  connectionTestMsg.value = ''
  outputTestMsg.value = ''
  connectionLatency.value = null
  outputLatency.value = null
  configChangedBeforeSave.value = false
  lastHandledToken = props.saveReceiptToken || 0
  lastHandledSuccessMsg = props.saveSuccessMsg || ''

  if (props.connection) {
    form.id = props.connection.id
    form.name = props.connection.name
    form.protocol = props.connection.protocol
    form.baseUrl = props.connection.baseUrl
    form.modelId = props.connection.modelId
    form.authMode = props.connection.authMode
    form.apiKey = '' // Never echoes
    form.clearApiKey = false
    form.outputMode = props.connection.outputMode
    form.timeoutSec = props.connection.timeoutSec
    form.maxOutputTokens = props.connection.maxOutputTokens
    form.reasoningEffort = props.connection.reasoningEffort
    form.enabled = props.connection.enabled
    form.version = props.connection.version

    connectionTestStatus.value = props.connection.connectionTest
    outputTestStatus.value = props.connection.outputTest
  } else {
    form.id = undefined
    form.name = ''
    form.protocol = 'chat_completions'
    form.baseUrl = ''
    form.modelId = ''
    form.authMode = 'bearer'
    form.apiKey = ''
    form.clearApiKey = false
    form.outputMode = 'json_schema'
    form.timeoutSec = 45
    form.maxOutputTokens = 8192
    form.reasoningEffort = ''
    form.enabled = false
    form.version = undefined

    connectionTestStatus.value = 'untested'
    outputTestStatus.value = 'untested'
  }

  savedConfigSnapshot.value = getTestConfigString()
}

watch(
  () => [props.open, props.connection?.id] as const,
  ([isOpen, connId], prev) => {
    const [prevOpen, prevConnId] = prev || []
    if (isOpen) {
      const isSwitching = connId !== prevConnId || !prevOpen
      if (isSwitching) {
        resetForm()
      }
    }
  },
  { immediate: true }
)

watch(
  () => [props.saveReceiptToken, props.saveSuccessMsg] as const,
  ([token, msg]) => {
    if (!props.open) return
    const tokenChanged = token !== undefined && token > 0 && token !== lastHandledToken
    const msgChanged = Boolean(msg) && msg !== lastHandledSuccessMsg && !props.saveError && !props.saving

    if (tokenChanged || msgChanged) {
      if (token !== undefined) lastHandledToken = token
      lastHandledSuccessMsg = msg || ''
      handleSaveSuccess()
    }
  }
)

watch(
  () => [
    props.connection?.version,
    props.connection?.enabled,
    props.connection?.connectionTest,
    props.connection?.outputTest
  ] as const,
  ([newVersion, newEnabled, newConnTest, newOutTest]) => {
    if (!props.open || !props.connection) return
    if (form.id === props.connection.id) {
      if (newVersion !== undefined) form.version = newVersion
      if (newEnabled !== undefined) form.enabled = Boolean(newEnabled)
      if (newConnTest) connectionTestStatus.value = newConnTest
      if (newOutTest) outputTestStatus.value = newOutTest
      savedConfigSnapshot.value = getTestConfigString()
    }
  }
)

// Check if test-affecting configuration changed
const isConfigDirty = computed(() => {
  if (!isEditing.value) return false
  const current = getTestConfigString()
  return (
    current !== savedConfigSnapshot.value ||
    !!form.apiKey?.trim() ||
    !!form.clearApiKey
  )
})

// Focus trap & ESC handling
useDialogFocus({
  open: toRef(props, 'open'),
  dialogRef,
  isBusy: () => props.saving || testingConnection.value || testingOutput.value,
  onEscape: () => {
    if (!props.saving && !testingConnection.value && !testingOutput.value) {
      emit('close')
    }
  }
})

// Rule: Cannot enable if config changed (must save disabled first), or tests haven't passed
const canEnable = computed(() => {
  if (!isEditing.value || !form.id) return false
  if (isConfigDirty.value) return false
  return connectionTestStatus.value === 'passed' && outputTestStatus.value === 'passed'
})

// Combined error
const activeError = computed(() => localError.value || props.saveError)

function clearActiveError() {
  localError.value = null
  emit('clearError')
}

// Run connection test
async function handleTestConnection() {
  if (!form.id || !isEditing.value) return
  if (isConfigDirty.value || testingConnection.value || testingOutput.value || props.saving) return

  clearActiveError()
  const thisSeq = ++requestSeq
  const thisId = form.id

  testingConnection.value = true
  connectionTestMsg.value = ''
  connectionLatency.value = null

  try {
    const res = await testConnection(thisId, 'connection')

    let allConns: Connection[] = []
    let refreshFailed = false
    try {
      allConns = await listConnections()
    } catch {
      refreshFailed = true
    }

    // Protection against late arrival or drawer switch/close
    if (thisSeq !== requestSeq || !props.open || form.id !== thisId) {
      return
    }

    if (!refreshFailed) {
      const updated = allConns.find((c) => c.id === thisId)
      if (updated) {
        form.version = updated.version
        form.enabled = updated.enabled
        connectionTestStatus.value = updated.connectionTest
        outputTestStatus.value = updated.outputTest
        savedConfigSnapshot.value = getTestConfigString()
        emit('updated', updated)
      } else {
        connectionTestStatus.value = res.passed ? 'passed' : 'failed'
      }
    } else {
      form.version = -1
      localError.value = new Error('测试完成但刷新连接状态失败，当前配置版本已不可信，请刷新列表。')
    }

    // Retain round's message & latency
    connectionTestMsg.value = res.message
    connectionLatency.value = res.latencyMs
    if (!res.passed) {
      connectionTestStatus.value = 'failed'
    }
  } catch (err) {
    let refreshFailed = false
    try {
      const allConns = await listConnections()
      if (thisSeq === requestSeq && props.open && form.id === thisId) {
        const updated = allConns.find((c) => c.id === thisId)
        if (updated) {
          form.version = updated.version
          form.enabled = updated.enabled
          connectionTestStatus.value = updated.connectionTest
          outputTestStatus.value = updated.outputTest
          savedConfigSnapshot.value = getTestConfigString()
          emit('updated', updated)
        }
      }
    } catch {
      refreshFailed = true
    }

    if (thisSeq === requestSeq && props.open && form.id === thisId) {
      connectionTestStatus.value = 'failed'
      if (refreshFailed) {
        form.version = -1
        localError.value = new Error('连接测试失败且刷新最新状态失败，当前配置版本已不可信，请刷新列表。')
      } else {
        localError.value = err
      }
    }
  } finally {
    if (thisSeq === requestSeq) {
      testingConnection.value = false
    }
  }
}

// Run output capability test
async function handleTestOutput() {
  if (!form.id || !isEditing.value) return
  if (isConfigDirty.value || testingConnection.value || testingOutput.value || props.saving) return

  clearActiveError()
  const thisSeq = ++requestSeq
  const thisId = form.id

  testingOutput.value = true
  outputTestMsg.value = ''
  outputLatency.value = null

  try {
    const res = await testConnection(thisId, 'output')

    let allConns: Connection[] = []
    let refreshFailed = false
    try {
      allConns = await listConnections()
    } catch {
      refreshFailed = true
    }

    if (thisSeq !== requestSeq || !props.open || form.id !== thisId) {
      return
    }

    if (!refreshFailed) {
      const updated = allConns.find((c) => c.id === thisId)
      if (updated) {
        form.version = updated.version
        form.enabled = updated.enabled
        connectionTestStatus.value = updated.connectionTest
        outputTestStatus.value = updated.outputTest
        savedConfigSnapshot.value = getTestConfigString()
        emit('updated', updated)
      } else {
        outputTestStatus.value = res.passed ? 'passed' : 'failed'
      }
    } else {
      form.version = -1
      localError.value = new Error('测试完成但刷新连接状态失败，当前配置版本已不可信，请刷新列表。')
    }

    // Retain round's message & latency
    outputTestMsg.value = res.message
    outputLatency.value = res.latencyMs
    if (!res.passed) {
      outputTestStatus.value = 'failed'
    }
  } catch (err) {
    let refreshFailed = false
    try {
      const allConns = await listConnections()
      if (thisSeq === requestSeq && props.open && form.id === thisId) {
        const updated = allConns.find((c) => c.id === thisId)
        if (updated) {
          form.version = updated.version
          form.enabled = updated.enabled
          connectionTestStatus.value = updated.connectionTest
          outputTestStatus.value = updated.outputTest
          savedConfigSnapshot.value = getTestConfigString()
          emit('updated', updated)
        }
      }
    } catch {
      refreshFailed = true
    }

    if (thisSeq === requestSeq && props.open && form.id === thisId) {
      outputTestStatus.value = 'failed'
      if (refreshFailed) {
        form.version = -1
        localError.value = new Error('能力测试失败且刷新最新状态失败，当前配置版本已不可信，请刷新列表。')
      } else {
        localError.value = err
      }
    }
  } finally {
    if (thisSeq === requestSeq) {
      testingOutput.value = false
    }
  }
}

function handleSubmit() {
  if (props.saving || testingConnection.value || testingOutput.value) return
  clearActiveError()

  if (form.version === -1) {
    localError.value = new Error('当前连接版本已不可信，请刷新页面重新获取后再保存')
    return
  }

  // Validation
  if (!form.name.trim()) {
    localError.value = new Error('请填写连接名称')
    return
  }
  if (!form.baseUrl.trim()) {
    localError.value = new Error('请填写服务地址 (Base URL)')
    return
  }
  if (!form.modelId.trim()) {
    localError.value = new Error('请填写模型 ID')
    return
  }

  // Remember if configuration changed before save
  configChangedBeforeSave.value = isConfigDirty.value

  // If configuration changed, enforce enabled = false
  let shouldEnable = form.enabled
  if (isConfigDirty.value) {
    shouldEnable = false
    form.enabled = false
  } else if (form.enabled && !canEnable.value) {
    localError.value = new Error('必须双项测试均通过后方可启用模型连接')
    return
  }

  // Build clean payload
  const payload: ConnectionFormData = {
    id: form.id,
    name: form.name.trim(),
    protocol: form.protocol,
    baseUrl: form.baseUrl.trim(),
    modelId: form.modelId.trim(),
    authMode: form.authMode,
    outputMode: form.outputMode,
    timeoutSec: Number(form.timeoutSec) || 45,
    maxOutputTokens: Number(form.maxOutputTokens) || 8192,
    reasoningEffort: form.reasoningEffort,
    enabled: shouldEnable,
    version: form.version
  }

  if (form.apiKey?.trim()) {
    payload.apiKey = form.apiKey.trim()
  }
  if (form.clearApiKey) {
    payload.clearApiKey = true
  }

  emit('save', payload)
}
</script>

<template>
  <div v-if="open" class="drawer-backdrop" @click.self="!saving && !testingConnection && !testingOutput && emit('close')">
    <div
      ref="dialogRef"
      class="drawer"
      role="dialog"
      aria-modal="true"
      aria-labelledby="drawer-title"
    >
      <!-- Header -->
      <div class="drawer-header">
        <div>
          <h2 id="drawer-title" class="drawer-title">
            {{ isEditing ? '编辑模型连接' : '新增模型连接' }}
          </h2>
          <p class="drawer-subtitle">填写部署服务器可访问的模型服务</p>
        </div>
        <button
          type="button"
          class="close-btn"
          aria-label="关闭抽屉"
          :disabled="saving || testingConnection || testingOutput"
          @click="emit('close')"
        >
          ✕
        </button>
      </div>

      <!-- Content -->
      <form class="drawer-body" @submit.prevent="handleSubmit">
        <ErrorAlert
          v-if="activeError"
          :error="activeError"
          @dismiss="clearActiveError"
        />

        <div v-if="saveSuccessMsg" class="save-success-banner" role="status">
          <span>✓ {{ saveSuccessMsg }}</span>
        </div>

        <!-- Section: 基本信息 -->
        <div class="form-section">
          <h3 class="section-title">基本信息</h3>
          <div class="form-group">
            <label class="form-label required" for="conn-name">连接名称</label>
            <input
              id="conn-name"
              v-model="form.name"
              type="text"
              class="form-input"
              placeholder="例如：公司内网模型"
              required
              :disabled="saving || testingConnection || testingOutput"
            />
          </div>
        </div>

        <!-- Section: 连接设置 -->
        <div class="form-section">
          <h3 class="section-title">连接设置</h3>

          <div class="grid-2">
            <div class="form-group">
              <label class="form-label required" for="conn-protocol">接口协议</label>
              <select
                id="conn-protocol"
                v-model="form.protocol"
                class="form-select"
                :disabled="saving || testingConnection || testingOutput"
              >
                <option value="chat_completions">OpenAI 兼容 · Chat Completions</option>
                <option value="responses">Responses</option>
              </select>
            </div>

            <div class="form-group">
              <label class="form-label required" for="conn-model-id">模型 ID</label>
              <input
                id="conn-model-id"
                v-model="form.modelId"
                type="text"
                class="form-input"
                placeholder="支持手动填写模型 ID"
                required
                :disabled="saving || testingConnection || testingOutput"
              />
              <p class="form-hint">支持手动填写模型 ID</p>
            </div>
          </div>

          <div class="form-group">
            <label class="form-label required" for="conn-base-url">服务地址 (Base URL)</label>
            <input
              id="conn-base-url"
              v-model="form.baseUrl"
              type="url"
              class="form-input"
              placeholder="填写你们的模型服务或网关地址，如 https://models.example.internal/v1"
              required
              :disabled="saving || testingConnection || testingOutput"
            />
            <p class="form-hint">填写部署服务器可访问的 Base URL</p>
          </div>

          <div class="grid-2">
            <div class="form-group">
              <label class="form-label required" for="conn-auth-mode">鉴权方式</label>
              <select
                id="conn-auth-mode"
                v-model="form.authMode"
                class="form-select"
                :disabled="saving || testingConnection || testingOutput"
              >
                <option value="bearer">API Key (Bearer)</option>
                <option value="none">无鉴权 (None)</option>
              </select>
            </div>

            <div v-if="form.authMode === 'bearer'" class="form-group">
              <div class="label-with-badge">
                <label class="form-label" for="conn-api-key">API Key</label>
                <span
                  v-if="isEditing && props.connection?.credentialConfigured"
                  class="configured-badge"
                >
                  已配置
                </span>
              </div>
              <input
                id="conn-api-key"
                v-model="form.apiKey"
                type="password"
                class="form-input"
                autocomplete="new-password"
                :placeholder="
                  isEditing && props.connection?.credentialConfigured
                    ? (form.clearApiKey ? '已选择清除密钥' : '留空保留原密钥')
                    : '输入 API Key'
                "
                :disabled="form.clearApiKey || saving || testingConnection || testingOutput"
              />
              <div
                v-if="isEditing && props.connection?.credentialConfigured"
                class="clear-key-option"
              >
                <label class="checkbox-label">
                  <input
                    v-model="form.clearApiKey"
                    type="checkbox"
                    :disabled="saving || testingConnection || testingOutput"
                    @change="form.apiKey = ''"
                  />
                  <span>清除已配置密钥</span>
                </label>
              </div>
              <p class="form-hint">
                {{
                  isEditing && props.connection?.credentialConfigured
                    ? '留空保留原密钥；勾选清除已配置密钥可删除旧凭据'
                    : '密钥加密保存，不可通过界面逆向查阅明文'
                }}
              </p>
            </div>
          </div>

          <div class="form-group">
            <label class="form-label required" for="conn-output-mode">输出格式</label>
            <select
              id="conn-output-mode"
              v-model="form.outputMode"
              class="form-select"
              :disabled="saving || testingConnection || testingOutput"
            >
              <option value="json_schema">JSON Schema (严格)</option>
              <option value="json_object">JSON Object</option>
              <option value="text">纯文本</option>
            </select>
            <p class="form-hint">以实际能力测试结果为准</p>
          </div>

          <!-- Advanced Collapsible -->
          <div class="advanced-container">
            <button
              type="button"
              class="advanced-toggle"
              @click="showAdvanced = !showAdvanced"
            >
              <span>{{ showAdvanced ? '▼' : '▶' }} 高级设置</span>
              <span class="advanced-summary">
                超时 {{ form.timeoutSec }} 秒 · 最大输出 {{ form.maxOutputTokens }} tokens
                {{ form.reasoningEffort ? `· 推理 ${form.reasoningEffort}` : '' }}
              </span>
            </button>

            <div v-if="showAdvanced" class="advanced-fields">
              <div class="grid-3">
                <div class="form-group">
                  <label class="form-label" for="conn-timeout">超时时间 (秒: 5..45)</label>
                  <input
                    id="conn-timeout"
                    v-model.number="form.timeoutSec"
                    type="number"
                    min="5"
                    max="45"
                    class="form-input"
                    :disabled="saving || testingConnection || testingOutput"
                  />
                </div>

                <div class="form-group">
                  <label class="form-label" for="conn-tokens">最大 Tokens (256..16384)</label>
                  <input
                    id="conn-tokens"
                    v-model.number="form.maxOutputTokens"
                    type="number"
                    min="256"
                    max="16384"
                    step="256"
                    class="form-input"
                    :disabled="saving || testingConnection || testingOutput"
                  />
                </div>

                <div class="form-group">
                  <label class="form-label" for="conn-effort">推理强度</label>
                  <select
                    id="conn-effort"
                    v-model="form.reasoningEffort"
                    class="form-select"
                    :disabled="saving || testingConnection || testingOutput"
                  >
                    <option value="">默认 / 供应商自定</option>
                    <option value="low">Low (低)</option>
                    <option value="medium">Medium (中)</option>
                    <option value="high">High (高)</option>
                  </select>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- Section: 连接与能力测试 -->
        <div class="form-section">
          <h3 class="section-title">连接与能力测试</h3>

          <div v-if="!isEditing" class="test-notice">
            <span>ℹ️ 请先保存当前模型配置，保存后即可直接在此发起两项测试并启用。</span>
          </div>

          <div v-else-if="isConfigDirty" class="test-warning">
            <span>⚠️ 检测到当前表单配置有修改，请先保存配置后再测试已保存的连接。</span>
          </div>

          <div class="test-row">
            <div class="test-info">
              <span class="test-name">服务连接</span>
              <StatusBadge
                :status="testingConnection ? 'testing' : connectionTestStatus"
                type="test"
              />
              <span v-if="connectionLatency !== null" class="latency-text">
                {{ connectionLatency }}ms
              </span>
            </div>
            <button
              type="button"
              class="btn btn-secondary btn-sm"
              :disabled="!isEditing || isConfigDirty || testingConnection || testingOutput || saving"
              @click="handleTestConnection"
            >
              {{ testingConnection ? '测试中...' : '测试连接' }}
            </button>
          </div>
          <p v-if="connectionTestMsg" class="test-msg">
            {{ connectionTestMsg }}
          </p>

          <div class="test-row">
            <div class="test-info">
              <span class="test-name">结构化输出</span>
              <StatusBadge
                :status="testingOutput ? 'testing' : outputTestStatus"
                type="test"
              />
              <span v-if="outputLatency !== null" class="latency-text">
                {{ outputLatency }}ms
              </span>
            </div>
            <button
              type="button"
              class="btn btn-secondary btn-sm"
              :disabled="!isEditing || isConfigDirty || testingConnection || testingOutput || saving"
              @click="handleTestOutput"
            >
              {{ testingOutput ? '测试中...' : '测试输出能力' }}
            </button>
          </div>
          <p v-if="outputTestMsg" class="test-msg">
            {{ outputTestMsg }}
          </p>

          <p class="test-tip">
            使用示例内容测试，可能产生少量模型调用费用。
          </p>
        </div>

        <!-- Section: 启用状态 -->
        <div class="form-section">
          <div class="enable-row">
            <div>
              <span class="enable-label">启用模型连接</span>
              <p class="enable-desc">
                <span v-if="isConfigDirty" class="dirty-warn-text">
                  配置已变更，保存后服务端将重置测试状态。本次将保存为未启用，请保存并完成双项测试后再开启。
                </span>
                <span v-else-if="canEnable">
                  双项测试已通过，可随时启用或停用
                </span>
                <span v-else>
                  需服务连接与结构化输出两项测试均通过后方可启用
                </span>
              </p>
            </div>
            <label class="switch">
              <input
                v-model="form.enabled"
                type="checkbox"
                :disabled="!canEnable || saving || testingConnection || testingOutput"
              />
              <span class="slider" />
            </label>
          </div>
        </div>

        <button type="submit" style="display: none" />
      </form>

      <!-- Footer -->
      <div class="drawer-footer">
        <div class="footer-left">
          <span class="secret-shield">🔒 密钥加密保存，不回显</span>
        </div>
        <div class="footer-right">
          <button
            type="button"
            class="btn btn-secondary"
            :disabled="saving || testingConnection || testingOutput"
            @click="emit('close')"
          >
            取消
          </button>
          <button
            type="button"
            class="btn btn-primary"
            :disabled="saving || testingConnection || testingOutput"
            @click="handleSubmit"
          >
            {{ saving ? '保存中...' : '保存配置' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.drawer-backdrop {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background-color: rgba(15, 23, 42, 0.4);
  display: flex;
  justify-content: flex-end;
  z-index: 1000;
}

.drawer {
  background-color: #ffffff;
  width: 100%;
  max-width: 600px;
  height: 100%;
  display: flex;
  flex-direction: column;
  box-shadow: var(--shadow-lg);
  overflow: hidden;
  outline: none;
}

@media (max-width: 480px) {
  .drawer {
    max-width: 100%;
  }
}

.drawer-header {
  padding: 1.25rem 1.5rem;
  border-bottom: 1px solid var(--color-border);
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
}

.drawer-title {
  font-size: 1.125rem;
  font-weight: 600;
  color: var(--color-text-main);
}

.drawer-subtitle {
  font-size: 0.8125rem;
  color: var(--color-text-muted);
  margin-top: 0.25rem;
}

.close-btn {
  background: none;
  border: none;
  font-size: 1.25rem;
  color: var(--color-text-muted);
  cursor: pointer;
  padding: 0.25rem 0.5rem;
  line-height: 1;
}

.close-btn:hover:not(:disabled) {
  color: var(--color-text-main);
}

.drawer-body {
  flex: 1;
  overflow-y: auto;
  padding: 1.5rem;
}

.save-success-banner {
  background-color: var(--color-success-bg);
  border: 1px solid #bbf7d0;
  color: var(--color-success);
  font-size: 0.8125rem;
  font-weight: 500;
  padding: 0.625rem 0.875rem;
  border-radius: var(--radius-md);
  margin-bottom: 1rem;
}

.form-section {
  margin-bottom: 1.75rem;
  padding-bottom: 1.5rem;
  border-bottom: 1px solid #f1f5f9;
}

.form-section:last-of-type {
  border-bottom: none;
}

.section-title {
  font-size: 0.9375rem;
  font-weight: 600;
  color: var(--color-text-main);
  margin-bottom: 1rem;
  display: flex;
  align-items: center;
  gap: 0.5rem;
}

.section-title::before {
  content: '';
  display: inline-block;
  width: 3px;
  height: 14px;
  background-color: var(--color-primary);
  border-radius: 2px;
}

.grid-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 1rem;
}

.grid-3 {
  display: grid;
  grid-template-columns: 1fr 1fr 1fr;
  gap: 0.75rem;
}

@media (max-width: 500px) {
  .grid-2, .grid-3 {
    grid-template-columns: 1fr;
  }
}

.label-with-badge {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 0.375rem;
}

.configured-badge {
  font-size: 0.6875rem;
  background-color: var(--color-success-bg);
  color: var(--color-success);
  padding: 0.1rem 0.4rem;
  border-radius: 9999px;
  font-weight: 500;
}

.clear-key-option {
  margin-top: 0.375rem;
}

.checkbox-label {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.75rem;
  color: var(--color-danger);
  cursor: pointer;
}

.advanced-container {
  margin-top: 0.75rem;
  background-color: #f8fafc;
  border-radius: var(--radius-md);
  padding: 0.75rem 1rem;
}

.advanced-toggle {
  background: none;
  border: none;
  display: flex;
  justify-content: space-between;
  align-items: center;
  width: 100%;
  font-size: 0.8125rem;
  font-weight: 500;
  color: var(--color-text-sub);
  cursor: pointer;
  padding: 0;
}

.advanced-summary {
  font-size: 0.75rem;
  color: var(--color-text-muted);
}

.advanced-fields {
  margin-top: 1rem;
}

.test-notice, .test-warning {
  font-size: 0.8125rem;
  padding: 0.625rem 0.875rem;
  border-radius: var(--radius-md);
  margin-bottom: 1rem;
}

.test-notice {
  background-color: #eff6ff;
  color: var(--color-primary);
  border: 1px solid #bfdbfe;
}

.test-warning {
  background-color: var(--color-warning-bg);
  color: #c2410c;
  border: 1px solid #fed7aa;
}

.test-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 0.5rem 0;
}

.test-info {
  display: flex;
  align-items: center;
  gap: 0.75rem;
}

.test-name {
  font-size: 0.875rem;
  color: var(--color-text-main);
  min-width: 80px;
}

.latency-text {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  font-family: monospace;
}

.test-msg {
  font-size: 0.75rem;
  color: var(--color-text-sub);
  margin: -0.25rem 0 0.5rem 0;
  padding-left: 0.25rem;
  word-break: break-all;
}

.test-tip {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  margin-top: 0.75rem;
}

.enable-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.enable-label {
  font-size: 0.875rem;
  font-weight: 500;
  color: var(--color-text-main);
}

.enable-desc {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  margin-top: 0.25rem;
}

.dirty-warn-text {
  color: #c2410c;
  font-weight: 500;
}

/* Toggle Switch */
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

input:focus + .slider {
  box-shadow: 0 0 1px var(--color-primary);
}

input:checked + .slider:before {
  transform: translateX(20px);
}

input:disabled + .slider {
  opacity: 0.4;
  cursor: not-allowed;
}

.drawer-footer {
  padding: 1rem 1.5rem;
  border-top: 1px solid var(--color-border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  background-color: #ffffff;
}

.secret-shield {
  font-size: 0.75rem;
  color: var(--color-text-muted);
}

.footer-right {
  display: flex;
  gap: 0.75rem;
}
</style>
