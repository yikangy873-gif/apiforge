<script setup lang="ts">
import { ref, reactive, computed, watch, onUnmounted } from 'vue'
import type {
  Connection,
  ConnectionFormData,
  TestStatus,
} from '../../api/admin'
import {
  testModelConnection,
  listModelConnections,
} from '../../api/admin'
import {
  X,
  CheckCircle2,
  AlertTriangle,
  AlertCircle,
  Loader2,
  Sliders,
  ChevronDown,
  ChevronUp,
} from 'lucide-vue-next'

const props = withDefaults(
  defineProps<{
    open: boolean
    connection: Connection | null
    saving?: boolean
    saveError?: string | null
    saveSuccessMsg?: string
    saveSuccessVersion?: number
  }>(),
  {
    saving: false,
    saveError: null,
    saveSuccessMsg: '',
    saveSuccessVersion: undefined,
  }
)

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'save', data: ConnectionFormData): void
  (e: 'updated', connection: Connection): void
  (e: 'clearError'): void
}>()

const isEditing = computed(() => !!props.connection?.id)
const showAdvanced = ref(false)

const testingConnection = ref(false)
const testingOutput = ref(false)
const connectionTestStatus = ref<TestStatus>('untested')
const outputTestStatus = ref<TestStatus>('untested')
const connectionTestMsg = ref('')
const outputTestMsg = ref('')
const connectionLatency = ref<number | null>(null)
const outputLatency = ref<number | null>(null)

const localError = ref<string | null>(null)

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
  version: undefined,
})

const activeEditingId = ref<string | undefined>(undefined)
const savedConfigSnapshot = ref<string>('')

function getConnectionConfigString(conn: Connection | null | undefined): string {
  if (!conn) return ''
  return JSON.stringify({
    protocol: conn.protocol,
    baseUrl: (conn.baseUrl || '').trim(),
    modelId: (conn.modelId || '').trim(),
    authMode: conn.authMode,
    outputMode: conn.outputMode,
    timeoutSec: Number(conn.timeoutSec) || 45,
    maxOutputTokens: Number(conn.maxOutputTokens) || 8192,
    reasoningEffort: conn.reasoningEffort || '',
  })
}

function getCurrentFormConfigString(): string {
  return JSON.stringify({
    protocol: form.protocol,
    baseUrl: form.baseUrl.trim(),
    modelId: form.modelId.trim(),
    authMode: form.authMode,
    outputMode: form.outputMode,
    timeoutSec: Number(form.timeoutSec) || 45,
    maxOutputTokens: Number(form.maxOutputTokens) || 8192,
    reasoningEffort: form.reasoningEffort || '',
  })
}

let testSeq = 0
let isDisposed = false

function resetForm() {
  testSeq++
  localError.value = null
  showAdvanced.value = false
  testingConnection.value = false
  testingOutput.value = false
  connectionTestMsg.value = ''
  outputTestMsg.value = ''
  connectionLatency.value = null
  outputLatency.value = null

  if (props.connection) {
    activeEditingId.value = props.connection.id
    form.id = props.connection.id
    form.name = props.connection.name
    form.protocol = props.connection.protocol
    form.baseUrl = props.connection.baseUrl
    form.modelId = props.connection.modelId
    form.authMode = props.connection.authMode
    form.apiKey = '' // 永不回显已有密钥
    form.clearApiKey = false
    form.outputMode = props.connection.outputMode
    form.timeoutSec = props.connection.timeoutSec
    form.maxOutputTokens = props.connection.maxOutputTokens
    form.reasoningEffort = props.connection.reasoningEffort
    form.enabled = props.connection.enabled
    form.version = props.connection.version

    connectionTestStatus.value = props.connection.connectionTest
    outputTestStatus.value = props.connection.outputTest
    savedConfigSnapshot.value = getConnectionConfigString(props.connection)
  } else {
    activeEditingId.value = undefined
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
    savedConfigSnapshot.value = ''
  }
}

watch(
  () => [props.open, props.connection?.id] as const,
  ([isOpen, connId]) => {
    if (isOpen) {
      if (connId !== activeEditingId.value || !activeEditingId.value) {
        resetForm()
      }
    } else {
      activeEditingId.value = undefined
      testSeq++
    }
  },
  { immediate: true }
)

onUnmounted(() => {
  isDisposed = true
  testSeq++
})

// 仅在明确保存成功时清理提交时的临时密钥
watch(
  () => props.saveSuccessVersion,
  (newVer) => {
    if (newVer !== undefined && newVer !== null) {
      form.apiKey = ''
      form.clearApiKey = false
    }
  }
)

// 当服务端返回新的 Connection 时（例如保存成功或测试完成刷新）：
// 1. 严格以服务端 Connection 重建基线（绝不取未保存的 form）；
// 2. 同步版本号与测试状态；
// 3. 不清空用户正在输入的临时密钥（仅保存成功时由 saveSuccessVersion 清理）；
// 4. 校验同一模型 ID 与代次，防止迟到请求覆写用户正在编辑的另一个模型；
// 5. 不覆写用户在此期间修改的新编辑；
watch(
  () => props.connection,
  (newConn) => {
    if (isDisposed || !props.open || !newConn || !activeEditingId.value || newConn.id !== activeEditingId.value) {
      return
    }

    // 以服务端返回的持久化数据重建配置基线
    savedConfigSnapshot.value = getConnectionConfigString(newConn)

    // 同步服务端版本号与测试状态
    if (newConn.version !== undefined) {
      form.version = newConn.version
    }
    connectionTestStatus.value = newConn.connectionTest
    outputTestStatus.value = newConn.outputTest
  },
  { deep: true }
)

const isConfigDirty = computed(() => {
  if (!isEditing.value) return false
  const current = getCurrentFormConfigString()
  return (
    current !== savedConfigSnapshot.value ||
    !!form.apiKey?.trim() ||
    !!form.clearApiKey
  )
})

const canEnable = computed(() => {
  if (!isEditing.value || !form.id) return false
  if (isConfigDirty.value) return false
  return connectionTestStatus.value === 'passed' && outputTestStatus.value === 'passed'
})

const activeError = computed(() => localError.value || props.saveError)

function handleSubmit() {
  localError.value = null
  if (!form.name.trim()) {
    localError.value = '请输入连接名称'
    return
  }
  if (!form.baseUrl.trim()) {
    localError.value = '请输入模型 Base URL'
    return
  }
  if (!form.modelId.trim()) {
    localError.value = '请输入模型标识 (Model ID)'
    return
  }
  if (form.enabled && !canEnable.value) {
    localError.value = '必须先保存并测试通过连接测试和输出测试，方可开启启用。'
    return
  }

  emit('save', {
    id: form.id,
    name: form.name.trim(),
    protocol: form.protocol,
    baseUrl: form.baseUrl.trim(),
    modelId: form.modelId.trim(),
    authMode: form.authMode,
    apiKey: form.apiKey?.trim() || undefined,
    clearApiKey: form.clearApiKey ? true : undefined,
    outputMode: form.outputMode,
    timeoutSec: Number(form.timeoutSec) || 45,
    maxOutputTokens: Number(form.maxOutputTokens) || 8192,
    reasoningEffort: form.reasoningEffort || '',
    enabled: form.enabled,
    version: form.version,
  })
}

async function handleTestConnection() {
  if (!form.id || !isEditing.value) return
  if (isConfigDirty.value || testingConnection.value || testingOutput.value || props.saving) return

  const targetId = form.id
  const currentSeq = ++testSeq
  localError.value = null
  testingConnection.value = true
  connectionTestMsg.value = ''
  connectionLatency.value = null

  try {
    const res = await testModelConnection(targetId, 'connection')
    if (isDisposed || testSeq !== currentSeq || !props.open || form.id !== targetId || activeEditingId.value !== targetId) return

    connectionTestStatus.value = res.passed ? 'passed' : 'failed'
    connectionTestMsg.value = res.message || (res.passed ? '连接测试通过' : '连接测试失败')
    connectionLatency.value = res.latencyMs

    const list = await listModelConnections()
    if (isDisposed || testSeq !== currentSeq || !props.open || form.id !== targetId || activeEditingId.value !== targetId) return
    const updated = list.find((c) => c.id === targetId)
    if (updated) {
      emit('updated', updated)
    }
  } catch (err: any) {
    if (!isDisposed && testSeq === currentSeq && props.open && form.id === targetId && activeEditingId.value === targetId) {
      connectionTestStatus.value = 'failed'
      connectionTestMsg.value = err?.message || '测试连接发生异常'
    }
  } finally {
    if (!isDisposed && testSeq === currentSeq && form.id === targetId) {
      testingConnection.value = false
    }
  }
}

async function handleTestOutput() {
  if (!form.id || !isEditing.value) return
  if (isConfigDirty.value || testingConnection.value || testingOutput.value || props.saving) return

  const targetId = form.id
  const currentSeq = ++testSeq
  localError.value = null
  testingOutput.value = true
  outputTestMsg.value = ''
  outputLatency.value = null

  try {
    const res = await testModelConnection(targetId, 'output')
    if (isDisposed || testSeq !== currentSeq || !props.open || form.id !== targetId || activeEditingId.value !== targetId) return

    outputTestStatus.value = res.passed ? 'passed' : 'failed'
    outputTestMsg.value = res.message || (res.passed ? '输出能力测试通过' : '输出测试失败')
    outputLatency.value = res.latencyMs

    const list = await listModelConnections()
    if (isDisposed || testSeq !== currentSeq || !props.open || form.id !== targetId || activeEditingId.value !== targetId) return
    const updated = list.find((c) => c.id === targetId)
    if (updated) {
      emit('updated', updated)
    }
  } catch (err: any) {
    if (!isDisposed && testSeq === currentSeq && props.open && form.id === targetId && activeEditingId.value === targetId) {
      outputTestStatus.value = 'failed'
      outputTestMsg.value = err?.message || '测试输出发生异常'
    }
  } finally {
    if (!isDisposed && testSeq === currentSeq && form.id === targetId) {
      testingOutput.value = false
    }
  }
}

defineExpose({
  form,
  isConfigDirty,
  canEnable,
  handleSubmit,
  handleTestConnection,
  handleTestOutput,
  savedConfigSnapshot,
})
</script>

<template>
  <div v-if="open" class="drawer-overlay" @click.self="emit('close')">
    <div class="drawer" role="dialog" aria-modal="true" :aria-label="isEditing ? '编辑模型连接' : '新增模型连接'">
      <!-- 抽屉头部 -->
      <div class="drawer-header">
        <div class="drawer-title-group">
          <h2 class="drawer-title">
            {{ isEditing ? '编辑模型连接' : '新增模型连接' }}
          </h2>
          <span v-if="form.version !== undefined" class="version-tag">
            v{{ form.version }}
          </span>
        </div>
        <button type="button" class="close-btn" @click="emit('close')" aria-label="关闭">
          <X :size="18" />
        </button>
      </div>

      <!-- 提示与错误信息 -->
      <div v-if="activeError" class="drawer-alert error">
        <AlertCircle :size="16" />
        <span>{{ activeError }}</span>
      </div>
      <div v-if="saveSuccessMsg" class="drawer-alert success">
        <CheckCircle2 :size="16" />
        <span>{{ saveSuccessMsg }}</span>
      </div>

      <!-- 抽屉表单主体 -->
      <form class="drawer-body" @submit.prevent="handleSubmit">
        <fieldset :disabled="saving" class="drawer-fieldset">
        <div class="form-group">
          <label class="form-label required">连接名称</label>
          <input
            v-model="form.name"
            type="text"
            class="input"
            placeholder="如：DeepSeek Chat 生产实例"
            required
          />
        </div>

        <div class="form-group">
          <label class="form-label required">接口协议</label>
          <div class="radio-group">
            <label class="radio-label">
              <input
                v-model="form.protocol"
                type="radio"
                value="chat_completions"
              />
              <span>Chat Completions (OpenAI / DeepSeek / 通用兼容)</span>
            </label>
            <label class="radio-label">
              <input
                v-model="form.protocol"
                type="radio"
                value="responses"
              />
              <span>Responses API</span>
            </label>
          </div>
        </div>

        <div class="form-group">
          <label class="form-label required">Base URL</label>
          <input
            v-model="form.baseUrl"
            type="url"
            class="input"
            placeholder="https://api.deepseek.com/v1"
            required
          />
        </div>

        <div class="form-group">
          <label class="form-label required">模型标识 (Model ID)</label>
          <input
            v-model="form.modelId"
            type="text"
            class="input"
            placeholder="deepseek-chat"
            required
          />
        </div>

        <div class="form-group">
          <label class="form-label">认证模式</label>
          <select v-model="form.authMode" class="input">
            <option value="bearer">Bearer Token (Header: Authorization)</option>
            <option value="none">无认证 / 本地网关免认证</option>
          </select>
        </div>

        <div v-if="form.authMode === 'bearer'" class="form-group">
          <label class="form-label">
            API Key
            <span v-if="connection?.credentialConfigured" class="credential-hint">
              (已配置 · 留空保留原密钥)
            </span>
          </label>
          <input
            v-model="form.apiKey"
            type="password"
            autocomplete="new-password"
            class="input"
            :placeholder="connection?.credentialConfigured ? '留空保留已有密钥' : '请输入 API 密钥'"
          />
          <label v-if="isEditing && connection?.credentialConfigured" class="checkbox-label clear-key">
            <input v-model="form.clearApiKey" type="checkbox" />
            <span>清除当前已存储的密钥</span>
          </label>
        </div>

        <div class="form-group">
          <label class="form-label">输出模式 (Output Mode)</label>
          <select v-model="form.outputMode" class="input">
            <option value="json_schema">json_schema (严格结构化输出)</option>
            <option value="json_object">json_object (JSON 报文输出)</option>
            <option value="text">text (自由文本模式)</option>
          </select>
        </div>

        <!-- 高级设置折叠 -->
        <div class="advanced-section">
          <button
            type="button"
            class="advanced-toggle"
            @click="showAdvanced = !showAdvanced"
          >
            <Sliders :size="14" />
            <span>高级参数 (超时、Token、推理力度)</span>
            <ChevronUp v-if="showAdvanced" :size="14" />
            <ChevronDown v-else :size="14" />
          </button>

          <div v-if="showAdvanced" class="advanced-fields">
            <div class="form-group">
              <label class="form-label">超时时间 (秒，5..45)</label>
              <input
                v-model.number="form.timeoutSec"
                type="number"
                min="5"
                max="45"
                class="input"
              />
            </div>
            <div class="form-group">
              <label class="form-label">最大输出 Token (256..16384)</label>
              <input
                v-model.number="form.maxOutputTokens"
                type="number"
                min="256"
                max="16384"
                class="input"
              />
            </div>
            <div class="form-group">
              <label class="form-label">推理力度 (Reasoning Effort)</label>
              <select v-model="form.reasoningEffort" class="input">
                <option value="">默认 (关闭/未指定)</option>
                <option value="low">Low (快速)</option>
                <option value="medium">Medium (标准)</option>
                <option value="high">High (深度思考)</option>
              </select>
            </div>
          </div>
        </div>

        <!-- 启用状态与测试规则 -->
        <div class="form-group enable-group">
          <label class="checkbox-label enable-checkbox" :class="{ disabled: !canEnable && !form.enabled }">
            <input
              v-model="form.enabled"
              type="checkbox"
              :disabled="!canEnable && !form.enabled"
            />
            <span class="enable-text">启用该模型连接</span>
          </label>
          <div v-if="!canEnable" class="enable-hint">
            <AlertTriangle :size="13" />
            <span>须先保存并在当前配置下完成连接测试和输出测试通过，方可开启启用。</span>
          </div>
        </div>

        <!-- 测试面板（仅针对已有保存记录展示） -->
        <div v-if="isEditing && form.id" class="tests-card">
          <div class="tests-header">
            <span class="tests-title">模型可用性测试</span>
            <span v-if="isConfigDirty" class="dirty-hint">
              ⚠️ 配置已修改，须先保存配置才能测试
            </span>
          </div>

          <div class="test-row">
            <div class="test-info">
              <div class="test-name">1. 连接连通性测试</div>
              <div class="test-desc">
                校验服务地址、认证与握手响应
                <span v-if="connectionLatency !== null"> (耗时 {{ connectionLatency }}ms)</span>
              </div>
              <div v-if="connectionTestMsg" class="test-msg" :class="connectionTestStatus">
                {{ connectionTestMsg }}
              </div>
            </div>
            <div class="test-action">
              <span class="test-status-pill" :class="connectionTestStatus">
                {{ connectionTestStatus === 'passed' ? '已通过' : connectionTestStatus === 'failed' ? '失败' : '未测试' }}
              </span>
              <button
                type="button"
                class="btn btn-sm secondary"
                :disabled="isConfigDirty || testingConnection || testingOutput || saving"
                @click="handleTestConnection"
              >
                <Loader2 v-if="testingConnection" :size="12" class="spinning" />
                <span>{{ testingConnection ? '测试中...' : '测试连接' }}</span>
              </button>
            </div>
          </div>

          <div class="test-row">
            <div class="test-info">
              <div class="test-name">2. 模型输出能力测试</div>
              <div class="test-desc">
                校验当前输出模式（如结构化 JSON）能否成功生成
                <span v-if="outputLatency !== null"> (耗时 {{ outputLatency }}ms)</span>
              </div>
              <div v-if="outputTestMsg" class="test-msg" :class="outputTestStatus">
                {{ outputTestMsg }}
              </div>
            </div>
            <div class="test-action">
              <span class="test-status-pill" :class="outputTestStatus">
                {{ outputTestStatus === 'passed' ? '已通过' : outputTestStatus === 'failed' ? '失败' : '未测试' }}
              </span>
              <button
                type="button"
                class="btn btn-sm secondary"
                :disabled="isConfigDirty || testingConnection || testingOutput || saving"
                @click="handleTestOutput"
              >
                <Loader2 v-if="testingOutput" :size="12" class="spinning" />
                <span>{{ testingOutput ? '测试中...' : '测试输出' }}</span>
              </button>
            </div>
          </div>
        </div>
        </fieldset>

        <!-- 底部操作按钮 -->
        <div class="drawer-footer">
          <button type="button" class="btn secondary" @click="emit('close')">
            取消
          </button>
          <button type="submit" class="btn primary" :disabled="saving">
            <Loader2 v-if="saving" :size="14" class="spinning" />
            <span>{{ saving ? '保存中...' : '保存配置' }}</span>
          </button>
        </div>
      </form>
    </div>
  </div>
</template>

<style scoped>
.drawer-overlay {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.45);
  backdrop-filter: blur(2px);
  z-index: 100;
  display: flex;
  justify-content: flex-end;
}
.drawer {
  width: 560px;
  max-width: 90vw;
  height: 100%;
  background: #fff;
  box-shadow: -4px 0 20px rgba(0, 0, 0, 0.15);
  display: flex;
  flex-direction: column;
  overflow-y: auto;
}
.drawer-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 16px 20px;
  border-bottom: 1px solid var(--line);
}
.drawer-title-group {
  display: flex;
  align-items: center;
  gap: 8px;
}
.drawer-title {
  margin: 0;
  font-size: 16px;
  font-weight: 650;
  color: var(--title);
}
.version-tag {
  font-size: 11px;
  background: #f1f5f9;
  color: #64748b;
  padding: 1px 6px;
  border-radius: 4px;
}
.close-btn {
  border: 0;
  background: transparent;
  color: var(--muted);
  cursor: pointer;
  padding: 4px;
  border-radius: 4px;
}
.close-btn:hover {
  background: #f1f5f9;
  color: var(--ink);
}
.drawer-alert {
  margin: 12px 20px 0;
  padding: 8px 12px;
  border-radius: 6px;
  font-size: 12px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.drawer-alert.error {
  background: var(--danger-bg);
  color: var(--danger);
  border: 1px solid #fca5a5;
}
.drawer-alert.success {
  background: var(--ok-bg);
  color: var(--ok);
  border: 1px solid #86efac;
}
.drawer-body {
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 16px;
  flex: 1;
}
.drawer-fieldset {
  border: 0;
  margin: 0;
  padding: 0;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.drawer-fieldset:disabled {
  opacity: 0.7;
  pointer-events: none;
}
.form-group {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.form-label {
  font-size: 13px;
  font-weight: 550;
  color: #334155;
}
.form-label.required::after {
  content: ' *';
  color: var(--danger);
}
.credential-hint {
  font-weight: normal;
  font-size: 11px;
  color: var(--ok);
  margin-left: 4px;
}
.input {
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 7px 10px;
  font-size: 13px;
  color: var(--ink);
  background: #fff;
  outline: none;
}
.input:focus {
  border-color: var(--blue);
  box-shadow: 0 0 0 2px var(--blue-soft);
}
.radio-group {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.radio-label, .checkbox-label {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  cursor: pointer;
}
.clear-key {
  margin-top: 4px;
  font-size: 12px;
  color: var(--danger);
}
.advanced-section {
  border: 1px solid var(--line);
  border-radius: 6px;
  overflow: hidden;
}
.advanced-toggle {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border: 0;
  background: #f8fafc;
  color: #475569;
  font-size: 12px;
  font-weight: 550;
  cursor: pointer;
}
.advanced-fields {
  padding: 14px 12px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  border-top: 1px solid var(--line);
}
.enable-group {
  background: #f8fafc;
  padding: 12px;
  border-radius: 6px;
  border: 1px solid var(--line);
}
.enable-checkbox.disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.enable-text {
  font-weight: 600;
  font-size: 13px;
}
.enable-hint {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--warn);
  margin-top: 4px;
}
.tests-card {
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 12px;
  background: #fafbfc;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.tests-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.tests-title {
  font-size: 13px;
  font-weight: 600;
  color: #1e293b;
}
.dirty-hint {
  font-size: 11px;
  color: var(--warn);
}
.test-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 0;
  border-top: 1px solid var(--line);
}
.test-info {
  flex: 1;
}
.test-name {
  font-size: 12px;
  font-weight: 600;
  color: #334155;
}
.test-desc {
  font-size: 11px;
  color: var(--muted);
  margin-top: 2px;
}
.test-msg {
  font-size: 11px;
  margin-top: 4px;
}
.test-msg.passed {
  color: var(--ok);
}
.test-msg.failed {
  color: var(--danger);
}
.test-action {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 6px;
}
.test-status-pill {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 10px;
  background: #f1f5f9;
  color: #64748b;
}
.test-status-pill.passed {
  background: var(--ok-bg);
  color: var(--ok);
}
.test-status-pill.failed {
  background: var(--danger-bg);
  color: var(--danger);
}
.btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  padding: 7px 16px;
  border-radius: 6px;
  border: 1px solid var(--line);
  background: #fff;
  color: var(--ink);
  cursor: pointer;
}
.btn-sm {
  padding: 4px 10px;
  font-size: 12px;
}
.btn.primary {
  background: var(--blue);
  color: #fff;
  border-color: var(--blue);
}
.btn.primary:hover:not(:disabled) {
  background: #0046ba;
}
.btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
.drawer-footer {
  margin-top: auto;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  padding-top: 16px;
  border-top: 1px solid var(--line);
}
.spinning {
  animation: spin 1s linear infinite;
}
@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
</style>
