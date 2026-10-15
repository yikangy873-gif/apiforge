<script setup lang="ts">
import { computed, ref, watch, onMounted, onUnmounted, nextTick } from 'vue'
import {
  Sparkles, X, Database, CheckCircle2, AlertTriangle, AlertCircle,
  Copy, Check, ChevronDown, ChevronUp, Loader2, ArrowUpRight, Plus
} from 'lucide-vue-next'
import type { Endpoint, EndpointInput, AgentContext } from '../../types'
import type { TableSelection } from '../../tableContext'
import {
  type SqlAgentStatus,
  type SqlAgentValidateResult,
  generateDraftUuid
} from '../../api/sqlAgent'
import { createSqlAgentController } from '../../sqlAgent'
import { formatSql } from '../../editorText'
import SqlAgentChatPane from './SqlAgentChatPane.vue'
import TablePickerDialog from './TablePickerDialog.vue'

const props = defineProps<{
  open: boolean
  appId: string
  endpoint: Endpoint | null
  form: EndpointInput
  datasourceName: string
  datasourceSchema?: string
  statusData: SqlAgentStatus | null
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'apply', patch: SqlAgentValidateResult['configPatch']): void
  (e: 'updateAgentContext', ctx: AgentContext): void
  (e: 'update:selectedTables', tables: TableSelection[]): void
  (e: 'goToTest'): void
}>()

const controller = createSqlAgentController({
  getCurrentForm: () => props.form,
  getCurrentEndpoint: () => props.endpoint,
  onApplySuccess: (patch) => {
    emit('apply', patch)
  },
  onUpdateAgentContext: (ctx) => {
    emit('updateAgentContext', ctx)
  }
})

// Table picker modal state
const showTablePicker = ref(false)
const showTableManager = showTablePicker // Backwards compatibility for existing tests/state

function openTablePicker() {
  showTablePicker.value = true
}

function closeTablePicker() {
  showTablePicker.value = false
}

function handleConfirmAddTables(tables: TableSelection[]) {
  emit('update:selectedTables', tables)
  closeTablePicker()
}

function handleRemoveSelectedTable(table: TableSelection) {
  const current = props.form.selectedTables || []
  const filtered = current.filter(
    t => !(t.name === table.name && (t.schema || '') === (table.schema || ''))
  )
  emit('update:selectedTables', filtered)
}

// Mobile / narrow screen tab switcher
const activeColumn = ref<'chat' | 'sql'>('chat')

// Dialog focus / Tab & ESC trap
const dialogRef = ref<HTMLElement | null>(null)
let previousActiveElement: HTMLElement | null = null
let isGlobalListenerAttached = false

function handleGlobalKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape') {
    emit('close')
  }
}

function attachGlobalListener() {
  if (isGlobalListenerAttached) return
  if (typeof window !== 'undefined') {
    window.addEventListener('keydown', handleGlobalKeydown)
    isGlobalListenerAttached = true
  }
}

function detachGlobalListener() {
  if (!isGlobalListenerAttached) return
  if (typeof window !== 'undefined') {
    window.removeEventListener('keydown', handleGlobalKeydown)
    isGlobalListenerAttached = false
  }
}

function handleOpenFocus() {
  previousActiveElement = typeof document !== 'undefined' ? (document.activeElement as HTMLElement | null) : null
  nextTick(() => {
    const target = dialogRef.value?.querySelector<HTMLElement>(
      '#sql-agent-chat-composer, textarea:not([disabled]), input:not([disabled]), button:not([disabled])'
    )
    target?.focus()
  })
}

function handleCloseFocus() {
  if (previousActiveElement && typeof previousActiveElement.focus === 'function') {
    previousActiveElement.focus()
  }
}

function handleDialogKeydown(e: KeyboardEvent) {
  if (e.key === 'Tab' && dialogRef.value) {
    const focusable = dialogRef.value.querySelectorAll<HTMLElement>(
      'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'
    )
    if (!focusable.length) return
    const first = focusable[0]
    const last = focusable[focusable.length - 1]
    if (e.shiftKey && document.activeElement === first) {
      e.preventDefault()
      last.focus()
    } else if (!e.shiftKey && document.activeElement === last) {
      e.preventDefault()
      first.focus()
    }
  }
}

// Draft UUID management for unsaved endpoints
const activeDraftId = ref<string>('')
let lastFormRef: EndpointInput | null = null

function getStableDraftId(form: EndpointInput): string {
  try {
    if (lastFormRef && lastFormRef !== form) {
      activeDraftId.value = generateDraftUuid()
    } else if (!activeDraftId.value) {
      activeDraftId.value = generateDraftUuid()
    }
  } catch {
    activeDraftId.value = ''
  }
  lastFormRef = form
  return activeDraftId.value
}

// Watch endpoint changes: when saved (endpoint has id), clear activeDraftId
watch(
  () => props.endpoint?.id,
  (newId) => {
    if (newId) {
      activeDraftId.value = ''
    }
  }
)

// Watch form reference changes for unsaved drafts: if form reference changes, assign new isolated draft UUID
watch(
  () => props.form,
  (newForm, oldForm) => {
    if (!props.endpoint?.id && oldForm && newForm !== oldForm) {
      try {
        activeDraftId.value = generateDraftUuid()
      } catch {
        activeDraftId.value = ''
      }
      lastFormRef = newForm
    }
  }
)

const resolvedEndpointId = computed(() => {
  if (props.endpoint?.id) {
    return props.endpoint.id
  }
  const draftId = getStableDraftId(props.form)
  return draftId ? `draft:${draftId}` : ''
})

// Scope synchronization
watch(
  () => [props.appId, resolvedEndpointId.value, props.form.datasourceId] as const,
  ([appId, endpointId, datasourceId]) => {
    controller.switchScope(
      { appId, endpointId, datasourceId },
      props.form.agentContext
    )
  },
  { immediate: true }
)

// External form object replacement or endpoint rowVersion change
watch(
  () => [props.form, props.endpoint?.rowVersion] as const,
  ([newForm, newRowVer], oldVal) => {
    if (oldVal && (newForm !== oldVal[0] || newRowVer !== oldVal[1])) {
      controller.syncExternalAgentContext(newForm.agentContext, true)
    }
  }
)

// External form/agentContext replacement synchronization
watch(
  () => props.form.agentContext,
  (newCtx) => {
    controller.syncExternalAgentContext(newCtx)
  }
)

// Open / Close synchronization
watch(
  () => props.open,
  (isOpen) => {
    controller.setOpen(isOpen)
    if (isOpen) {
      attachGlobalListener()
      handleOpenFocus()
    } else {
      detachGlobalListener()
      handleCloseFocus()
      showTableManager.value = false
    }
  },
  { immediate: true }
)

onUnmounted(() => {
  detachGlobalListener()
  controller.dispose()
})

const isProposalExpired = computed(() => controller.isProposalExpired())
const isPostApplyExpired = computed(() => {
  return (
    controller.conversation.isApplied.value &&
    controller.appliedBaselineSnapshot.value !== '' &&
    controller.captureInputsBaseline() !== controller.appliedBaselineSnapshot.value
  )
})
const canGenerate = computed(() => controller.canGenerate(props.statusData))

const canRetryPending = computed(() => !!controller.pendingCreate.value)
const canRetryPolling = computed(() => {
  return (
    !controller.pendingCreate.value &&
    !!controller.currentTaskId.value &&
    !!controller.activeTask.value &&
    ['queued', 'preparing_context', 'understanding', 'generating', 'validating'].includes(
      controller.activeTask.value.status
    )
  )
})

const displaySql = computed(() => {
  const rawSql = controller.activeProposal.value?.sql || ''
  if (!rawSql) return ''
  try {
    return formatSql(rawSql).formatted || rawSql
  } catch {
    return rawSql
  }
})

const canApplyProposal = computed(() => {
  return (
    !!controller.activeProposal.value &&
    !controller.conversation.isApplied.value &&
    !isProposalExpired.value &&
    !controller.applying.value &&
    !controller.isBusy.value &&
    !controller.cancelling.value
  )
})

const hasUnappliedProposal = computed(() => {
  return (
    !!controller.activeProposal.value &&
    !controller.conversation.isApplied.value &&
    !isProposalExpired.value
  )
})

const isTestDisabled = computed(() => {
  // If there's an unapplied proposal, disable test button to avoid testing old SQL
  if (hasUnappliedProposal.value) {
    return true
  }
  return false
})

const testButtonTitle = computed(() => {
  if (hasUnappliedProposal.value) {
    return '存在尚未应用的提案，请先应用到草稿再前往测试工作台，避免测试旧 SQL。'
  }
  return '切换到工作台测试选项卡并关闭弹窗'
})

const copySuccess = ref(false)

async function handleCopySql() {
  if (!controller.activeProposal.value?.sql) return
  try {
    await navigator.clipboard.writeText(controller.activeProposal.value.sql)
    copySuccess.value = true
    setTimeout(() => {
      copySuccess.value = false
    }, 1500)
  } catch {
    // clipboard fallback
  }
}

async function handleApply() {
  await controller.applyProposal()
}

function handleGoToTest() {
  if (isTestDisabled.value) return
  emit('goToTest')
  emit('close')
}

const canRefine = computed(() => controller.canRefine())

function handleSendMessage(text: string) {
  const currentBaseline = controller.captureInputsBaseline()
  if (
    !controller.pendingCreate.value ||
    controller.pendingCreate.value.inputsBaseline !== currentBaseline
  ) {
    controller.conversation.recordUserTurn(text, {
      requestJson: controller.conversation.requestJson.value,
      responseJson: controller.conversation.responseJson.value
    })
  }
  controller.businessLogic.value = text
  controller.generateTask(props.statusData, false)
}

function handleRefineMessage(text: string) {
  const currentBaseline = controller.captureInputsBaseline()
  if (
    !controller.pendingCreate.value ||
    controller.pendingCreate.value.inputsBaseline !== currentBaseline
  ) {
    controller.conversation.recordUserTurn(text, {
      requestJson: controller.conversation.requestJson.value,
      responseJson: controller.conversation.responseJson.value
    })
  }
  controller.businessLogic.value = text
  controller.refineTask(props.statusData)
}

function handleSubmitClarification() {
  controller.generateTask(props.statusData, true)
}

function handleNewConversation() {
  controller.newConversation()
}

function handleUpdateSelectedTables(tables: TableSelection[]) {
  emit('update:selectedTables', tables)
}
</script>

<template>
  <div
    v-if="open"
    class="modal-backdrop"
    @click.self="emit('close')"
    @keydown="handleDialogKeydown"
  >
    <div
      ref="dialogRef"
      class="sql-agent-modal"
      role="dialog"
      aria-modal="true"
      aria-labelledby="sql-agent-title"
    >
      <!-- Header -->
      <div class="modal-header">
        <div class="header-brand">
          <div class="brand-icon">
            <Sparkles :size="20" />
          </div>
          <div>
            <h2 id="sql-agent-title" class="header-title">SQL Agent</h2>
            <p class="header-subtitle">选好数据表，用对话生成 SQL</p>
          </div>
        </div>

        <div class="header-controls">
          <span v-if="statusData?.models?.[0]" class="model-tag">
            {{ statusData.models[0].name }}
          </span>
          <span v-else-if="statusData?.enabled" class="model-tag">
            本机适配器已就绪
          </span>
          <a
            v-if="statusData?.consoleUrl"
            :href="statusData.consoleUrl"
            target="_blank"
            rel="noopener noreferrer"
            class="console-btn-link"
          >
            模型管理 <ArrowUpRight :size="13" />
          </a>
          <button
            type="button"
            class="close-btn"
            aria-label="关闭"
            @click="emit('close')"
          >
            <X :size="18" />
          </button>
        </div>
      </div>

      <!-- Selected Tables Context Strip -->
      <div class="context-strip">
        <div class="strip-left">
          <Database :size="15" class="strip-icon" />
          <span class="strip-count">
            {{ (form.selectedTables?.length || 0) > 0 ? `已选 ${form.selectedTables!.length} 张表` : '未添加表（将从 SQL 自动识别）' }}
          </span>

          <div v-if="form.selectedTables?.length" class="table-pills">
            <span
              v-for="tbl in form.selectedTables"
              :key="`${tbl.schema || ''}.${tbl.name}`"
              class="table-pill"
              :title="tbl.schema ? `${tbl.schema}.${tbl.name}` : tbl.name"
            >
              <span class="pill-name">{{ tbl.schema ? `${tbl.schema}.${tbl.name}` : tbl.name }}</span>
              <button
                type="button"
                class="btn-pill-remove"
                :aria-label="`移除 ${tbl.schema ? tbl.schema + '.' : ''}${tbl.name}`"
                title="移除此表"
                @click.stop="handleRemoveSelectedTable(tbl)"
              >
                <X :size="11" />
              </button>
            </span>
          </div>
        </div>

        <div class="strip-right">
          <button
            type="button"
            class="btn-add-table"
            :disabled="!form.datasourceId"
            :title="!form.datasourceId ? '请先在工作区选择数据源' : '搜索并添加数据表'"
            @click="openTablePicker"
          >
            <Plus :size="13" />
            <span>添加表</span>
          </button>
        </div>
      </div>

      <!-- Table Picker Dialog (Teleported to body) -->
      <TablePickerDialog
        :open="showTablePicker"
        :datasource-id="form.datasourceId"
        :datasource-schema="datasourceSchema"
        :model-value="form.selectedTables ?? []"
        @close="closeTablePicker"
        @confirm="handleConfirmAddTables"
        @update:model-value="handleUpdateSelectedTables"
      />

      <!-- Status Alerts -->
      <div v-if="statusData && !statusData.enabled" class="alert-banner warning">
        <AlertTriangle :size="16" />
        <div class="alert-content">
          <div class="alert-title">SQL Agent 当前未启用</div>
          <div class="alert-desc">
            {{ statusData.message || '系统未开启单用户 Agent 服务或尚未配置合格的模型连接。' }}
            <a
              v-if="statusData.consoleUrl"
              :href="statusData.consoleUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="console-link"
            >
              前往管理台配置 &rarr;
            </a>
          </div>
        </div>
      </div>

      <div v-if="!endpoint?.id || endpoint?.rowVersion === undefined" class="alert-banner info draft-hint">
        <Sparkles :size="16" />
        <div class="alert-content">
          <div class="alert-title">无需先保存，可直接生成 SQL</div>
          <div class="alert-desc">
            生成后可预览并应用到当前草稿，确认无误后再保存。
          </div>
        </div>
      </div>

      <!-- Narrow screen tab bar -->
      <div class="mobile-tabs-bar">
        <button
          type="button"
          class="mobile-tab"
          :class="{ active: activeColumn === 'chat' }"
          @click="activeColumn = 'chat'"
        >
          对话生成
        </button>
        <button
          type="button"
          class="mobile-tab"
          :class="{ active: activeColumn === 'sql' }"
          @click="activeColumn = 'sql'"
        >
          SQL 预览
        </button>
      </div>

      <!-- Main Body: Two Columns (Conversation Left, SQL Preview Right) -->
      <div class="modal-body-split">
        <!-- Left: Conversation Area (~57%) -->
        <div class="col-conversation" :class="{ 'mobile-hidden': activeColumn !== 'chat' }">
          <SqlAgentChatPane
            :messages="controller.conversation.messages.value"
            :business-logic="controller.businessLogic.value"
            :inputs-list="controller.inputsList.value"
            :outputs-list="controller.outputsList.value"
            :relations-list="controller.relationsList.value"
            :request-json="controller.conversation.requestJson.value"
            :response-json="controller.conversation.responseJson.value"
            :request-error="controller.conversation.requestJsonError.value"
            :response-error="controller.conversation.responseJsonError.value"
            :is-busy="controller.isBusy.value"
            :is-creating="controller.isCreating.value"
            :cancelling="controller.cancelling.value"
            :task-error="controller.taskError.value"
            :task-error-code="controller.taskErrorCode.value"
            :task-request-id="controller.taskRequestId.value"
            :clarification-questions="controller.activeTask.value?.result?.questions"
            :clarification-answers="controller.clarificationAnswers.value"
            :can-send="canGenerate"
            :active-task-status="controller.activeTask.value?.status"
            :last-ready-task-id="controller.conversation.lastReadyTaskId.value"
            :can-refine="canRefine"
            :composer-text="controller.conversation.composerText.value"
            :current-task-id="controller.currentTaskId.value"
            :can-retry-pending="canRetryPending"
            :can-retry-polling="canRetryPolling"
            @send="handleSendMessage"
            @refine="handleRefineMessage"
            @submit-clarification="handleSubmitClarification"
            @retry-pending="controller.retryPendingCreate(statusData)"
            @retry-polling="controller.retryPolling(statusData)"
            @cancel="controller.cancelTask"
            @new-conversation="handleNewConversation"
            @update:request-json="controller.conversation.requestJson.value = $event"
            @update:response-json="controller.conversation.responseJson.value = $event"
            @update:clarification-answer="controller.clarificationAnswers.value[$event.id] = $event.val"
            @update:composer-text="controller.conversation.composerText.value = $event"
          />
        </div>

        <!-- Right: SQL Preview Only (~43%) -->
        <div class="col-sql-preview" :class="{ 'mobile-hidden': activeColumn !== 'sql' }">
          <div class="preview-header">
            <div class="header-heading">
              <span class="preview-title">SQL 预览</span>
              <div class="preview-status-badges">
                <span v-if="isPostApplyExpired" class="badge-status warning">
                  ⚠️ 提案已过期（草稿或配置已改，请重新生成）
                </span>
                <span v-else-if="controller.conversation.isApplied.value" class="badge-status applied">
                  <span class="pill-blue">已应用到草稿</span>
                  <span class="muted-note">待工作台测试</span>
                </span>
                <span v-else-if="isProposalExpired" class="badge-status warning">
                  ⚠️ 提案已过期（需求或配置已改，请重新生成）
                </span>
                <span v-else-if="controller.activeProposal.value" class="badge-status ready">
                  <span class="pill-green">静态校验通过</span>
                  <span class="muted-note">待工作台测试</span>
                </span>
                <span v-else-if="controller.isBusy.value" class="badge-status busy">
                  <Loader2 :size="12" class="spin" /> 生成中...
                </span>
                <span v-else class="badge-status-empty">
                  暂无提案
                </span>
              </div>
            </div>
          </div>

          <!-- Large SQL Editor View -->
          <div class="sql-code-container">
            <div class="code-toolbar">
              <span class="code-lang">PostgreSQL</span>
              <button
                v-if="controller.activeProposal.value?.sql"
                type="button"
                class="btn-copy"
                @click="handleCopySql"
              >
                <Check v-if="copySuccess" :size="12" />
                <Copy v-else :size="12" />
                <span>{{ copySuccess ? '已复制' : '复制' }}</span>
              </button>
            </div>

            <div v-if="controller.activeProposal.value?.sql" class="code-content-wrapper">
              <pre class="code-block"><code>{{ displaySql }}</code></pre>
            </div>
            <div v-else class="preview-empty-state">
              <Sparkles :size="32" class="empty-icon" />
              <div class="empty-title">在左侧描述需求生成 SQL</div>
              <div class="empty-subtitle">生成后将展示经静态校验合格的 SQL 预览</div>
            </div>
          </div>

          <!-- Helper and Error Diagnosis -->
          <div class="preview-footer-section">
            <div v-if="controller.applyError.value" class="apply-err-box" role="alert">
              <AlertCircle :size="14" />
              <span>{{ controller.applyError.value }}</span>
            </div>
            <div v-else class="helper-line">
              应用到草稿后，可在测试工作台验证结果
            </div>

            <!-- Two Prominent Adjacent Action Buttons -->
            <div class="action-buttons-group">
              <button
                type="button"
                class="btn btn-primary"
                :disabled="!canApplyProposal"
                @click="handleApply"
              >
                <Loader2 v-if="controller.applying.value" :size="14" class="spin" />
                <span>{{ controller.applying.value ? '验证应用中...' : '应用到草稿' }}</span>
              </button>
              <button
                type="button"
                class="btn btn-outline"
                :disabled="isTestDisabled"
                :title="testButtonTitle"
                @click="handleGoToTest"
              >
                <span>前往测试工作台 ↗</span>
              </button>
            </div>
          </div>
        </div>
      </div>

      <!-- Modal Footer -->
      <div class="modal-footer">
        <div class="footer-tip">
          <span v-if="hasUnappliedProposal" class="tip-warning">草稿待应用 · 测试由你在工作台发起</span>
          <span v-else-if="controller.conversation.isApplied.value" class="tip-success">已应用到草稿 · 可前往测试工作台验证</span>
          <span v-else>草稿待应用 · 测试由你在工作台发起</span>
        </div>

        <div class="footer-actions">
          <button
            type="button"
            class="btn btn-secondary"
            @click="emit('close')"
          >
            关闭
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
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
  padding: 24px;
}

.sql-agent-modal {
  background-color: #ffffff;
  border-radius: 12px;
  box-shadow: 0 25px 50px -12px rgba(0, 0, 0, 0.25);
  width: 94vw;
  max-width: 1360px;
  height: 91vh;
  max-height: 91vh;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  outline: none;
  font-family: inherit;
  font-size: 12.5px;
  color: #0f172a;
}

/* Header */
.modal-header {
  padding: 12px 20px;
  border-bottom: 1px solid #e2e8f0;
  display: flex;
  justify-content: space-between;
  align-items: center;
  background-color: #ffffff;
  flex-shrink: 0;
}

.header-brand {
  display: flex;
  align-items: center;
  gap: 12px;
}

.brand-icon {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  background: linear-gradient(135deg, #2563eb, #3b82f6);
  display: flex;
  align-items: center;
  justify-content: center;
  color: #ffffff;
}

.header-title {
  font-size: 16px;
  font-weight: 700;
  color: #0f172a;
  margin: 0;
  line-height: 1.25;
}

.header-subtitle {
  font-size: 12px;
  color: #64748b;
  margin: 2px 0 0;
}

.header-controls {
  display: flex;
  align-items: center;
  gap: 10px;
}

.model-tag {
  font-size: 12px;
  color: #2563eb;
  background-color: #eff6ff;
  border: 1px solid #bfdbfe;
  padding: 3px 8px;
  border-radius: 6px;
}

.console-btn-link {
  font-size: 12px;
  color: #475569;
  border: 1px solid #cbd5e1;
  padding: 3px 8px;
  border-radius: 6px;
  text-decoration: none;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-family: inherit;
}

.console-btn-link:hover {
  background-color: #f1f5f9;
  color: #0f172a;
}

.close-btn {
  background: none;
  border: none;
  color: #64748b;
  cursor: pointer;
  padding: 4px;
  border-radius: 6px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.close-btn:hover {
  background-color: #f1f5f9;
  color: #0f172a;
}

/* Context Strip */
.context-strip {
  padding: 8px 20px;
  background-color: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  flex-shrink: 0;
  gap: 12px;
  min-height: 42px;
  box-sizing: border-box;
}

.strip-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.strip-icon {
  color: #2563eb;
  flex-shrink: 0;
}

.strip-count {
  font-weight: 500;
  color: #334155;
  white-space: nowrap;
}

.table-pills {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  align-items: center;
}

.table-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  background-color: #eff6ff;
  border: 1px solid #bfdbfe;
  color: #1e40af;
  padding: 2px 6px 2px 8px;
  border-radius: 4px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 11.5px;
  line-height: 1.3;
}

.pill-name {
  white-space: nowrap;
}

.btn-pill-remove {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: transparent;
  border: none;
  padding: 0;
  color: #3b82f6;
  cursor: pointer;
  border-radius: 2px;
  line-height: 1;
  transition: all 0.12s;
}

.btn-pill-remove:hover {
  color: #dc2626;
  background-color: #fee2e2;
}

.strip-right {
  display: flex;
  align-items: center;
  flex-shrink: 0;
}

.btn-add-table {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  background-color: #ffffff;
  border: 1px solid #cbd5e1;
  color: #2563eb;
  padding: 4px 12px;
  border-radius: 6px;
  font-size: 12px;
  cursor: pointer;
  font-weight: 600;
  font-family: inherit;
  transition: all 0.15s ease;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.04);
}

.btn-add-table:hover:not(:disabled) {
  background-color: #eff6ff;
  border-color: #93c5fd;
  color: #1d4ed8;
}

.btn-add-table:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.muted-hint {
  color: #94a3b8;
  font-size: 11.5px;
}

.btn-manage-tables {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  background-color: #ffffff;
  border: 1px solid #cbd5e1;
  color: #334155;
  padding: 3px 8px;
  border-radius: 6px;
  font-size: 12px;
  cursor: pointer;
  font-weight: 500;
  font-family: inherit;
}

.btn-manage-tables:hover {
  background-color: #f1f5f9;
  border-color: #94a3b8;
}

/* Table manager panel */
.table-manager-pane {
  background-color: #ffffff;
  border-bottom: 2px solid #e2e8f0;
  max-height: 260px;
  overflow-y: auto;
  padding: 10px 20px;
  flex-shrink: 0;
}

.pane-action-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 8px;
}

.pane-action-title {
  font-size: 13px;
  font-weight: 600;
  color: #1e293b;
}

.btn-collapse-pane {
  background: none;
  border: none;
  color: #2563eb;
  font-size: 12px;
  cursor: pointer;
  font-family: inherit;
}

/* Alert banners */
.alert-banner {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 8px 20px;
  font-size: 12px;
  flex-shrink: 0;
}

.alert-banner.warning {
  background-color: #fffbeb;
  color: #92400e;
  border-bottom: 1px solid #fde68a;
}

.alert-banner.info {
  background-color: #eff6ff;
  color: #1e40af;
  border-bottom: 1px solid #bfdbfe;
}

.alert-title {
  font-weight: 600;
}

.alert-desc {
  margin-top: 2px;
}

.console-link {
  color: #2563eb;
  text-decoration: underline;
  margin-left: 4px;
}

/* Mobile Tabs */
.mobile-tabs-bar {
  display: none;
  background-color: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
}

.mobile-tab {
  flex: 1;
  padding: 8px;
  border: none;
  background: none;
  font-size: 12px;
  font-weight: 500;
  color: #64748b;
  cursor: pointer;
  font-family: inherit;
}

.mobile-tab.active {
  color: #2563eb;
  border-bottom: 2px solid #2563eb;
  background-color: #ffffff;
}

/* Split Columns */
.modal-body-split {
  flex: 1;
  display: flex;
  min-height: 0;
  overflow: hidden;
}

.col-conversation {
  flex: 0 0 57%;
  width: 57%;
  max-width: 57%;
  min-width: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
  border-right: 1px solid #e2e8f0;
}

.col-sql-preview {
  flex: 0 0 43%;
  width: 43%;
  max-width: 43%;
  min-width: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
  background-color: #f8fafc;
}

/* SQL Preview Column */
.preview-header {
  padding: 10px 20px;
  background-color: #ffffff;
  border-bottom: 1px solid #e2e8f0;
  flex-shrink: 0;
}

.header-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.preview-title {
  font-size: 13px;
  font-weight: 700;
  color: #0f172a;
}

.preview-status-badges {
  display: flex;
  align-items: center;
  gap: 8px;
}

.badge-status {
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.badge-status.ready {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.badge-status.applied {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.pill-green {
  background-color: #ecfdf5;
  color: #059669;
  border: 1px solid #a7f3d0;
  padding: 2px 6px;
  border-radius: 4px;
  font-weight: 600;
  font-size: 11px;
}

.pill-blue {
  background-color: #eff6ff;
  color: #2563eb;
  border: 1px solid #bfdbfe;
  padding: 2px 6px;
  border-radius: 4px;
  font-weight: 600;
  font-size: 11px;
}

.muted-note {
  color: #64748b;
  font-size: 11px;
}

.badge-status.warning {
  color: #d97706;
}

.badge-status.busy {
  color: #2563eb;
}

.badge-status-empty {
  font-size: 12px;
  color: #94a3b8;
  background: transparent;
  border: none;
  padding: 0;
  margin: 0;
  display: inline-flex;
  align-items: center;
}

/* SQL Code Container */
.sql-code-container {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-height: 0;
  min-width: 0;
  width: 100%;
  max-width: 100%;
  padding: 10px 16px;
  overflow: hidden;
}

.code-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 12px;
  background-color: #0f172a;
  border-top-left-radius: 8px;
  border-top-right-radius: 8px;
  border-bottom: 1px solid #334155;
  flex-shrink: 0;
  min-width: 0;
  max-width: 100%;
}

.code-lang {
  font-size: 11px;
  font-weight: 600;
  color: #94a3b8;
  letter-spacing: 0.05em;
  text-transform: uppercase;
}

.btn-copy {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  background-color: #1e293b;
  border: 1px solid #475569;
  color: #f1f5f9;
  font-size: 11.5px;
  padding: 2px 6px;
  border-radius: 4px;
  cursor: pointer;
  font-family: inherit;
}

.btn-copy:hover {
  background-color: #334155;
}

.code-content-wrapper {
  flex: 1;
  background-color: #090d16;
  border-bottom-left-radius: 8px;
  border-bottom-right-radius: 8px;
  overflow: auto;
  min-width: 0;
  max-width: 100%;
  padding: 10px 14px;
}

.code-block {
  margin: 0;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  line-height: 1.55;
  color: #e2e8f0;
  white-space: pre;
  min-width: 0;
}

.preview-empty-state {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  background-color: #ffffff;
  border: 1px dashed #cbd5e1;
  border-radius: 8px;
  padding: 28px;
  text-align: center;
}

.empty-icon {
  color: #94a3b8;
  margin-bottom: 10px;
}

.empty-title {
  font-size: 13px;
  font-weight: 600;
  color: #334155;
  margin-bottom: 4px;
}

.empty-subtitle {
  font-size: 12px;
  color: #94a3b8;
}

/* Footer Section of Right Column */
.preview-footer-section {
  padding: 10px 16px;
  background-color: #ffffff;
  border-top: 1px solid #e2e8f0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  flex-shrink: 0;
}

.helper-line {
  font-size: 12px;
  color: #64748b;
}

.apply-err-box {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: #dc2626;
  background-color: #fef2f2;
  padding: 6px 8px;
  border-radius: 4px;
}

.action-buttons-group {
  display: flex;
  gap: 10px;
}

.btn {
  padding: 7px 14px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 500;
  font-family: inherit;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  cursor: pointer;
  transition: all 0.15s ease;
}

.btn-primary {
  background-color: #2563eb;
  border: 1px solid #2563eb;
  color: #ffffff;
  flex: 1;
}

.btn-primary:hover:not(:disabled) {
  background-color: #1d4ed8;
  border-color: #1d4ed8;
}

.btn-primary:disabled {
  background-color: #94a3b8;
  border-color: #94a3b8;
  cursor: not-allowed;
}

.btn-outline {
  background-color: #ffffff;
  border: 1px solid #2563eb;
  color: #2563eb;
  flex: 1;
}

.btn-outline:hover:not(:disabled) {
  background-color: #eff6ff;
}

.btn-outline:disabled {
  border-color: #cbd5e1;
  color: #94a3b8;
  cursor: not-allowed;
}

/* Modal Footer */
.modal-footer {
  padding: 10px 20px;
  background-color: #ffffff;
  border-top: 1px solid #e2e8f0;
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-shrink: 0;
}

.footer-tip {
  font-size: 12px;
  color: #64748b;
}

.tip-warning {
  color: #d97706;
}

.tip-success {
  color: #059669;
}

.btn-secondary {
  background-color: #f1f5f9;
  border: 1px solid #cbd5e1;
  color: #475569;
  padding: 5px 12px;
  border-radius: 6px;
  font-size: 12px;
  font-family: inherit;
  cursor: pointer;
}

.btn-secondary:hover {
  background-color: #e2e8f0;
  color: #0f172a;
}

/* Narrow screen responsiveness */
@media (max-width: 900px) {
  .mobile-tabs-bar {
    display: flex;
  }
  .modal-body-split {
    flex-direction: column;
  }
  .col-conversation,
  .col-sql-preview {
    flex: 1 1 auto;
    width: 100%;
    max-width: 100%;
    min-width: 0;
    border-right: none;
  }
  .mobile-hidden {
    display: none !important;
  }
}
</style>
