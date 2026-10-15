<script setup lang="ts">
import { computed, ref, watch, onMounted, onUnmounted, nextTick } from 'vue'
import {
  Sparkles, X, Database, CheckCircle2, AlertTriangle, AlertCircle,
  Copy, Check, ArrowRight, RefreshCw, Loader2, Send, Code2, Sliders, FileText
} from 'lucide-vue-next'
import type { Endpoint, EndpointInput, ParamRow, ResponseShape, AgentContext } from '../../types'
import type { SqlAgentStatus, SqlAgentValidateResult } from '../../api/sqlAgent'
import { createSqlAgentController } from '../../sqlAgent'

const props = defineProps<{
  open: boolean
  appId: string
  endpoint: Endpoint | null
  form: EndpointInput
  datasourceName: string
  statusData: SqlAgentStatus | null
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'apply', patch: SqlAgentValidateResult['configPatch']): void
  (e: 'updateAgentContext', ctx: AgentContext): void
}>()

const controller = createSqlAgentController({
  getCurrentForm: () => props.form,
  getCurrentEndpoint: () => props.endpoint,
  onApplySuccess: (patch) => {
    emit('apply', patch)
    emit('close')
  },
  onUpdateAgentContext: (ctx) => {
    emit('updateAgentContext', ctx)
  }
})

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
      '#sql-agent-business-logic, input:not([disabled]), textarea:not([disabled]), button:not([disabled])'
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

function handleAddInput() {
  controller.addInput(controller.newInput.value, props.form.datasourceId)
  controller.newInput.value = ''
}
function handleAddOutput() {
  controller.addOutput(controller.newOutput.value, props.form.datasourceId)
  controller.newOutput.value = ''
}
function handleAddRelation() {
  controller.addRelation(controller.newRelation.value, props.form.datasourceId)
  controller.newRelation.value = ''
}

// Scope synchronization
watch(
  () => [props.appId, props.endpoint?.id || '', props.form.datasourceId] as const,
  ([appId, endpointId, datasourceId]) => {
    controller.switchScope(
      { appId, endpointId, datasourceId },
      props.form.agentContext
    )
  },
  { immediate: true }
)

// External form object replacement or endpoint rowVersion change (external reload / save)
watch(
  () => [props.form, props.endpoint?.rowVersion] as const,
  ([newForm, newRowVer], oldVal) => {
    if (oldVal && (newForm !== oldVal[0] || newRowVer !== oldVal[1])) {
      controller.syncExternalAgentContext(newForm.agentContext, true)
    }
  }
)

// External form/agentContext replacement synchronization (Defect 8)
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
    }
  },
  { immediate: true }
)

onUnmounted(() => {
  detachGlobalListener()
  controller.dispose()
})

const isProposalExpired = computed(() => controller.isProposalExpired())
const canGenerate = computed(() => controller.canGenerate(props.statusData))

const totalContextColumns = computed(() => {
  if (!controller.activeTask.value?.contextTables?.length) return 0
  return controller.activeTask.value.contextTables.reduce((acc, t) => acc + (t.columnCount || 0), 0)
})

const copySuccess = ref(false)
const activeTab = ref<'sql' | 'params' | 'requestExample' | 'outputs' | 'diff'>('sql')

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
            <Sparkles :size="20" class="sparkle-svg" />
          </div>
          <div>
            <h2 id="sql-agent-title" class="header-title">SQL Agent</h2>
            <p class="header-subtitle">描述需求，生成 SQL 与接口配置</p>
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
            模型管理 &rarr;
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

      <!-- Metadata Strip -->
      <div class="meta-strip">
        <div class="meta-item">
          <span class="meta-label">数据源</span>
          <span class="meta-value">
            <Database :size="13" class="meta-icon" />
            {{ datasourceName || '未关联数据源' }}
          </span>
        </div>

        <div class="meta-divider" />

        <div class="meta-item">
          <span class="meta-value">
            {{ (form.selectedTables?.length || 0) > 0 ? `已选 ${form.selectedTables!.length} 张表` : '0 手选表（后端将从 SQL 自动识别）' }}
          </span>
          <span v-if="controller.activeTask.value?.contextTables?.length" class="ready-badge">
            <CheckCircle2 :size="12" /> 已合并上下文：{{ controller.activeTask.value.contextTables.length }} 张表（共 {{ totalContextColumns }} 列）
          </span>
          <span v-else-if="(form.selectedTables?.length || 0) > 0" class="info-badge">
            <CheckCircle2 :size="12" /> 已手选表
          </span>
        </div>

        <div v-if="controller.activeTask.value?.contextTables?.length" class="table-chips">
          <span
            v-for="tbl in controller.activeTask.value.contextTables"
            :key="`${tbl.schema}.${tbl.name}`"
            class="table-chip"
          >
            {{ tbl.schema ? `${tbl.schema}.${tbl.name}` : tbl.name }}
            <span v-if="tbl.columnCount !== undefined" class="col-count">({{ tbl.columnCount }}列)</span>
          </span>
        </div>
        <div v-else-if="form.selectedTables?.length" class="table-chips">
          <span
            v-for="tbl in form.selectedTables"
            :key="`${tbl.schema}.${tbl.name}`"
            class="table-chip"
          >
            {{ tbl.name }}
          </span>
        </div>
      </div>

      <!-- Service Unavailable Banner -->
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
          <div v-if="statusData.errorCode || statusData.requestId" class="error-meta" style="margin-top: 4px; font-size: 11px; opacity: 0.85;">
            <span v-if="statusData.errorCode">错误代码: {{ statusData.errorCode }}</span>
            <span v-if="statusData.requestId" style="margin-left: 8px;">请求ID: {{ statusData.requestId }}</span>
          </div>
        </div>
      </div>

      <!-- New Endpoint Unsaved Banner -->
      <div v-if="!endpoint?.id || endpoint?.rowVersion === undefined" class="alert-banner info">
        <AlertCircle :size="16" />
        <div class="alert-content">
          <div class="alert-title">接口草稿尚未保存</div>
          <div class="alert-desc">
            必须先在工作台手动保存接口草稿以取得服务端 ID 与版本号，然后方可由 SQL Agent 进行安全生成。
          </div>
        </div>
      </div>

      <!-- Main Body: Two Columns -->
      <div class="modal-body-split">
        <!-- Left: Requirements & Clarifications -->
        <div class="left-col">
          <div class="pane-title">需求描述</div>

          <!-- Business logic -->
          <div class="field-block">
            <label for="sql-agent-business-logic" class="field-label required">业务需求描述</label>
            <textarea
              id="sql-agent-business-logic"
              v-model="controller.businessLogic.value"
              class="text-area-input"
              rows="4"
              placeholder="例如：按订单编号查询工单和操作人信息。io.order_id 关联 co.order_id，返回单条对象..."
              :disabled="controller.isBusy.value || controller.cancelling.value"
              @input="controller.onBusinessLogicInput(form.datasourceId)"
            />
          </div>

          <!-- Inputs -->
          <div class="field-block">
            <label for="sql-agent-input-field" class="field-label">输入参数说明</label>
            <div class="tag-input-row">
              <input
                id="sql-agent-input-field"
                v-model="controller.newInput.value"
                type="text"
                class="field-input"
                placeholder="例如：order_code 必填"
                :disabled="controller.isBusy.value || controller.cancelling.value"
                @keydown.enter.prevent="handleAddInput"
              />
              <button
                type="button"
                class="btn btn-secondary btn-sm"
                :disabled="controller.isBusy.value || controller.cancelling.value || !controller.newInput.value.trim()"
                @click="handleAddInput"
              >
                添加
              </button>
            </div>
            <div v-if="controller.inputsList.value.length" class="tag-list">
              <span v-for="(item, idx) in controller.inputsList.value" :key="idx" class="spec-tag">
                {{ item }}
                <button
                  type="button"
                  class="tag-del"
                  :disabled="controller.isBusy.value || controller.cancelling.value"
                  @click="controller.removeInput(idx, form.datasourceId)"
                >
                  &times;
                </button>
              </span>
            </div>
          </div>

          <!-- Outputs -->
          <div class="field-block">
            <label for="sql-agent-output-field" class="field-label">输出字段说明</label>
            <div class="tag-input-row">
              <input
                id="sql-agent-output-field"
                v-model="controller.newOutput.value"
                type="text"
                class="field-input"
                placeholder="例如：orderCode, operatorTypeName"
                :disabled="controller.isBusy.value || controller.cancelling.value"
                @keydown.enter.prevent="handleAddOutput"
              />
              <button
                type="button"
                class="btn btn-secondary btn-sm"
                :disabled="controller.isBusy.value || controller.cancelling.value || !controller.newOutput.value.trim()"
                @click="handleAddOutput"
              >
                添加
              </button>
            </div>
            <div v-if="controller.outputsList.value.length" class="tag-list">
              <span v-for="(item, idx) in controller.outputsList.value" :key="idx" class="spec-tag">
                {{ item }}
                <button
                  type="button"
                  class="tag-del"
                  :disabled="controller.isBusy.value || controller.cancelling.value"
                  @click="controller.removeOutput(idx, form.datasourceId)"
                >
                  &times;
                </button>
              </span>
            </div>
          </div>

          <!-- Relations -->
          <div class="field-block">
            <label for="sql-agent-relation-field" class="field-label">表关联说明</label>
            <div class="tag-input-row">
              <input
                id="sql-agent-relation-field"
                v-model="controller.newRelation.value"
                type="text"
                class="field-input"
                placeholder="例如：orders.id = items.order_id (一对多)"
                :disabled="controller.isBusy.value || controller.cancelling.value"
                @keydown.enter.prevent="handleAddRelation"
              />
              <button
                type="button"
                class="btn btn-secondary btn-sm"
                :disabled="controller.isBusy.value || controller.cancelling.value || !controller.newRelation.value.trim()"
                @click="handleAddRelation"
              >
                添加
              </button>
            </div>
            <div v-if="controller.relationsList.value.length" class="tag-list">
              <span v-for="(item, idx) in controller.relationsList.value" :key="idx" class="spec-tag">
                {{ item }}
                <button
                  type="button"
                  class="tag-del"
                  :disabled="controller.isBusy.value || controller.cancelling.value"
                  @click="controller.removeRelation(idx, form.datasourceId)"
                >
                  &times;
                </button>
              </span>
            </div>
          </div>

          <!-- Clarification Questions with stable id/label-for (Defect 6) -->
          <div
            v-if="controller.activeTask.value?.status === 'needs_clarification' && controller.activeTask.value.result?.questions?.length"
            class="clarification-section"
          >
            <div class="clarify-header">
              <AlertCircle :size="15" />
              <span>Agent 追问澄清</span>
            </div>
            <div
              v-for="q in controller.activeTask.value.result.questions"
              :key="q.id"
              class="question-item"
            >
              <label :for="'clarify-q-' + q.id" class="q-text">{{ q.text || q.question }}</label>
              <input
                :id="'clarify-q-' + q.id"
                v-model="controller.clarificationAnswers.value[q.id]"
                type="text"
                class="field-input"
                placeholder="填写回答说明（必填）..."
                :disabled="controller.isBusy.value || controller.cancelling.value"
              />
            </div>
          </div>

          <!-- Error Alert with code and requestId visibility (Defect 7) -->
          <div v-if="controller.taskError.value" class="alert-banner danger">
            <AlertCircle :size="16" />
            <div class="alert-content">
              <div class="alert-desc">{{ controller.taskError.value }}</div>
              <div v-if="controller.taskErrorCode.value || controller.taskRequestId.value" class="alert-meta">
                <span v-if="controller.taskErrorCode.value" class="alert-meta-item">代码: {{ controller.taskErrorCode.value }}</span>
                <span v-if="controller.taskRequestId.value" class="alert-meta-item">请求 ID: {{ controller.taskRequestId.value }}</span>
              </div>
            </div>
          </div>

          <!-- Action Buttons with non-dead-end clarification & safe cancel (Defect 6 & 8) -->
          <div class="action-row">
            <!-- Creating state: local abort without remote cancel (Defect 8) -->
            <button
              v-if="controller.isCreating.value"
              type="button"
              class="btn btn-secondary"
              @click="controller.cancelTask"
            >
              <span>停止等待</span>
            </button>
            <!-- In-progress remote task: remote cancel with known taskId -->
            <button
              v-else-if="controller.isBusy.value || controller.cancelling.value"
              type="button"
              class="btn btn-secondary"
              :disabled="controller.cancelling.value"
              @click="controller.cancelTask"
            >
              <Loader2 v-if="controller.cancelling.value" :size="14" class="spin" />
              <span>{{ controller.cancelling.value ? '取消中...' : '取消进行中的任务' }}</span>
            </button>
            <template v-else-if="controller.activeTask.value?.status === 'needs_clarification'">
              <button
                type="button"
                class="btn btn-primary"
                :disabled="!canGenerate"
                @click="controller.generateTask(statusData, true)"
              >
                <Send :size="14" />
                <span>提交回答并继续</span>
              </button>
              <button
                type="button"
                class="btn btn-secondary"
                :disabled="!canGenerate"
                title="放弃当前追问，使用左侧最新修改的需求重新发起生成"
                @click="controller.generateTask(statusData, false)"
              >
                <RefreshCw :size="14" />
                <span>重新生成提案</span>
              </button>
            </template>
            <template v-else>
              <button
                v-if="controller.pendingCreate.value"
                type="button"
                class="btn btn-primary"
                :disabled="!canGenerate"
                @click="controller.retryPendingCreate(statusData)"
              >
                <RefreshCw :size="14" />
                <span>重试发起生成</span>
              </button>
              <button
                type="button"
                :class="['btn', controller.pendingCreate.value ? 'btn-secondary' : 'btn-primary']"
                :disabled="!canGenerate"
                @click="controller.generateTask(statusData, false)"
              >
                <Sparkles :size="14" />
                <span>生成 SQL 提案</span>
              </button>
            </template>

            <!-- Retry polling on network failure (Defect 6) -->
            <button
              v-if="!controller.isBusy.value && controller.taskError.value && controller.currentTaskId.value && controller.activeTask.value && !['ready', 'failed', 'cancelled', 'timed_out', 'interrupted', 'needs_clarification'].includes(controller.activeTask.value.status)"
              type="button"
              class="btn btn-secondary btn-sm"
              @click="controller.retryPolling(statusData)"
            >
              <RefreshCw :size="12" />
              <span>重试轮询状态</span>
            </button>

            <span v-if="controller.isBusy.value" class="status-indicator">
              <Loader2 :size="14" class="spin" />
              <span>{{ controller.activeTask.value?.status || '处理中...' }}</span>
            </span>
          </div>
        </div>

        <!-- Right: Proposal Preview & Diff -->
        <div class="right-col">
          <div class="right-header">
            <div class="pane-title">配置预览</div>
            <div class="preview-status-badges">
              <span v-if="isProposalExpired" class="badge-status warning">
                ⚠️ 提案已过期（需求或配置已改，请重新生成）
              </span>
              <span v-else-if="controller.activeProposal.value" class="badge-status ready">
                ✓ 提案就绪（尚未应用）
              </span>
              <span v-else-if="controller.isBusy.value" class="badge-status busy">
                生成中...
              </span>
              <span v-else class="badge-status empty">
                暂无提案
              </span>
            </div>
          </div>

          <!-- Sub Tabs -->
          <div class="preview-nav">
            <button
              type="button"
              class="nav-tab"
              :class="{ active: activeTab === 'sql' }"
              @click="activeTab = 'sql'"
            >
              SQL
            </button>
            <button
              type="button"
              class="nav-tab"
              :class="{ active: activeTab === 'params' }"
              @click="activeTab = 'params'"
            >
              入参 ({{ controller.activeProposal.value?.parameters.length || 0 }})
            </button>
            <button
              type="button"
              class="nav-tab"
              :class="{ active: activeTab === 'requestExample' }"
              @click="activeTab = 'requestExample'"
            >
              请求示例
            </button>
            <button
              type="button"
              class="nav-tab"
              :class="{ active: activeTab === 'outputs' }"
              @click="activeTab = 'outputs'"
            >
              出参 ({{ controller.activeProposal.value?.outputFields.length || 0 }})
            </button>
            <button
              type="button"
              class="nav-tab"
              :class="{ active: activeTab === 'diff' }"
              @click="activeTab = 'diff'"
            >
              差异对比
            </button>
          </div>

          <!-- Proposal Content Display -->
          <div v-if="controller.activeProposal.value" class="preview-content">
            <!-- SQL Tab -->
            <div v-if="activeTab === 'sql'" class="code-view">
              <div class="code-toolbar">
                <span class="code-lang">PostgreSQL</span>
                <button type="button" class="btn-copy" @click="handleCopySql">
                  <Check v-if="copySuccess" :size="12" />
                  <Copy v-else :size="12" />
                  <span>{{ copySuccess ? '已复制' : '复制' }}</span>
                </button>
              </div>
              <pre class="code-block"><code>{{ controller.activeProposal.value.sql }}</code></pre>
            </div>

            <!-- Params Tab -->
            <div v-else-if="activeTab === 'params'" class="table-view">
              <table class="preview-table">
                <thead>
                  <tr>
                    <th>参数名</th>
                    <th>类型</th>
                    <th>必填</th>
                    <th>取值路径</th>
                    <th>默认值</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="p in controller.activeProposal.value.parameters" :key="p.name">
                    <td class="font-mono">{{ p.name }}</td>
                    <td>{{ p.valueType }}<span v-if="p.itemType">[]</span></td>
                    <td>{{ p.required ? '是' : '否' }}</td>
                    <td class="font-mono">{{ p.requestPath || '-' }}</td>
                    <td>{{ p.defaultValue !== null && p.defaultValue !== undefined ? String(p.defaultValue) : '-' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>

            <!-- Request Example Tab -->
            <div v-else-if="activeTab === 'requestExample'" class="code-view">
              <div class="code-toolbar">
                <span class="code-lang">JSON 请求示例</span>
              </div>
              <pre class="code-block"><code>{{ controller.activeProposal.value.requestExample?.json || '{}' }}</code></pre>
            </div>

            <!-- Outputs Tab -->
            <div v-else-if="activeTab === 'outputs'" class="table-view">
              <table class="preview-table">
                <thead>
                  <tr>
                    <th>字段名</th>
                    <th>外形</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="f in controller.activeProposal.value.outputFields" :key="f">
                    <td class="font-mono">{{ f }}</td>
                    <td>{{ controller.activeProposal.value.responseContract.shape }}</td>
                  </tr>
                </tbody>
              </table>
            </div>

            <!-- Diff Tab: All 5 items (Defect 6 with full parameter review) -->
            <div v-else-if="activeTab === 'diff'" class="diff-view">
              <!-- 1. SQL Diff -->
              <div class="diff-card">
                <div class="diff-title">1. SQL 脚本变更</div>
                <div class="diff-box">
                  <div class="diff-side">
                    <div class="diff-side-label">当前草稿</div>
                    <pre class="diff-text"><code>{{ form.sql || '(空)' }}</code></pre>
                  </div>
                  <div class="diff-side proposal">
                    <div class="diff-side-label">Agent 提案</div>
                    <pre class="diff-text"><code>{{ controller.activeProposal.value.sql }}</code></pre>
                  </div>
                </div>
              </div>

              <!-- 2. Parameters Diff with full parameter objects -->
              <div class="diff-card">
                <div class="diff-title">2. 请求参数变更对比（包含类型、必填、可空、路径与默认值）</div>
                <div class="params-diff-container">
                  <div class="diff-side">
                    <div class="diff-side-label">当前草稿参数 ({{ form.params.length }})</div>
                    <div v-if="form.params.length === 0" class="diff-empty">(无参数)</div>
                    <table v-else class="preview-table mini">
                      <thead>
                        <tr>
                          <th>名称</th>
                          <th>类型</th>
                          <th>必填/空</th>
                          <th>取值路径</th>
                          <th>默认值</th>
                        </tr>
                      </thead>
                      <tbody>
                        <tr v-for="p in form.params" :key="p.name">
                          <td class="font-mono">{{ p.name }}</td>
                          <td>{{ p.type }}<span v-if="p.itemType">[]</span></td>
                          <td>{{ p.required ? '必填' : (p.nullable ? '可空' : '可选') }}</td>
                          <td class="font-mono">{{ p.requestPath || '-' }}</td>
                          <td>{{ p.defaultValue !== undefined && p.defaultValue !== null ? String(p.defaultValue) : '-' }}</td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                  <div class="diff-side proposal">
                    <div class="diff-side-label">Agent 提案参数 ({{ controller.activeProposal.value.parameters.length }})</div>
                    <div v-if="controller.activeProposal.value.parameters.length === 0" class="diff-empty">(无参数)</div>
                    <table v-else class="preview-table mini">
                      <thead>
                        <tr>
                          <th>名称</th>
                          <th>类型</th>
                          <th>必填/空</th>
                          <th>取值路径</th>
                          <th>默认值</th>
                        </tr>
                      </thead>
                      <tbody>
                        <tr v-for="p in controller.activeProposal.value.parameters" :key="p.name">
                          <td class="font-mono">{{ p.name }}</td>
                          <td>{{ p.valueType }}<span v-if="p.itemType">[]</span></td>
                          <td>{{ p.required ? '必填' : (p.nullable ? '可空' : '可选') }}</td>
                          <td class="font-mono">{{ p.requestPath || '-' }}</td>
                          <td>{{ p.defaultValue !== undefined && p.defaultValue !== null ? String(p.defaultValue) : '-' }}</td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                </div>
              </div>

              <!-- 3. Request Example Diff -->
              <div class="diff-card">
                <div class="diff-title">3. 请求示例 (jsonExample)</div>
                <div class="diff-box">
                  <div class="diff-side">
                    <div class="diff-side-label">当前示例</div>
                    <pre class="diff-text"><code>{{ form.jsonExample || '(空)' }}</code></pre>
                  </div>
                  <div class="diff-side proposal">
                    <div class="diff-side-label">Agent 提案</div>
                    <pre class="diff-text"><code>{{ controller.activeProposal.value.requestExample?.json || '{}' }}</code></pre>
                  </div>
                </div>
              </div>

              <!-- 4. Envelope Template Diff -->
              <div class="diff-card">
                <div class="diff-title">4. 响应信封规则 (Envelope Template)</div>
                <div class="diff-box">
                  <div class="diff-side">
                    <div class="diff-side-label">当前信封</div>
                    <div class="diff-val">{{ form.responseTemplate || '(未配置外壳)' }}</div>
                  </div>
                  <div class="diff-side proposal">
                    <div class="diff-side-label">Agent 提案</div>
                    <div class="diff-val clear-notice">
                      ⚠️ 清空外壳模板 (改用直出 {{ controller.activeProposal.value.responseContract.shape }})
                    </div>
                  </div>
                </div>
              </div>

              <!-- 5. Response Shape Diff -->
              <div class="diff-card">
                <div class="diff-title">5. 返回形态 (Response Shape)</div>
                <div class="diff-box">
                  <div class="diff-side">
                    <div class="diff-side-label">当前形态</div>
                    <div class="diff-val">{{ form.responseShape || 'rows' }}</div>
                  </div>
                  <div class="diff-side proposal">
                    <div class="diff-side-label">Agent 提案</div>
                    <div class="diff-val">{{ controller.activeProposal.value.responseContract.shape }}</div>
                  </div>
                </div>
              </div>
            </div>

            <!-- Change Summary & Notice -->
            <div class="summary-section">
              <div v-if="controller.activeProposal.value.changeSummary?.length" class="summary-list">
                <div class="summary-title">变更摘要：</div>
                <ul>
                  <li v-for="(sum, i) in controller.activeProposal.value.changeSummary" :key="i">
                    {{ sum }}
                  </li>
                </ul>
              </div>

              <div class="relation-notice">
                <span>ℹ️ 关系与约束依据你的说明与已选表结构，实际结果请通过工作台测试确认。</span>
              </div>
            </div>
          </div>

          <!-- Empty Preview Placeholder -->
          <div v-else class="preview-empty">
            <Sparkles :size="36" class="empty-icon" />
            <div class="empty-title">在左侧填写需求并点击生成</div>
            <div class="empty-subtitle">Agent 将生成静态检验合格的 SQL、请求入参与响应规则</div>
          </div>
        </div>
      </div>

      <!-- Footer -->
      <div class="modal-footer">
        <div class="footer-tip">
          <span v-if="controller.applyError.value" class="apply-err-text">❌ {{ controller.applyError.value }}</span>
          <span v-else>应用后可撤销；保存、测试和发布仍旧在工作台完成。</span>
        </div>

        <div class="footer-actions">
          <button
            type="button"
            class="btn btn-secondary"
            @click="emit('close')"
          >
            关闭
          </button>
          <button
            type="button"
            class="btn btn-primary"
            :disabled="!controller.activeProposal.value || isProposalExpired || controller.applying.value || controller.isBusy.value || controller.cancelling.value"
            @click="handleApply"
          >
            <Loader2 v-if="controller.applying.value" :size="14" class="spin" />
            <span>{{ controller.applying.value ? '验证中...' : '应用到工作台' }}</span>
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
  padding: 1rem;
}

.sql-agent-modal {
  background-color: #ffffff;
  border-radius: 12px;
  box-shadow: 0 20px 25px -5px rgba(0, 0, 0, 0.1), 0 10px 10px -5px rgba(0, 0, 0, 0.04);
  width: 95vw;
  max-width: 1100px;
  max-height: 90vh;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  outline: none;
}

.modal-header {
  padding: 1rem 1.5rem;
  border-bottom: 1px solid #e2e8f0;
  display: flex;
  justify-content: space-between;
  align-items: center;
  background-color: #ffffff;
}

.header-brand {
  display: flex;
  align-items: center;
  gap: 0.75rem;
}

.brand-icon {
  width: 36px;
  height: 36px;
  border-radius: 8px;
  background: linear-gradient(135deg, #2563eb, #3b82f6);
  display: flex;
  align-items: center;
  justify-content: center;
  color: #ffffff;
}

.header-title {
  font-size: 1.125rem;
  font-weight: 700;
  color: #0f172a;
  margin: 0;
}

.header-subtitle {
  font-size: 0.75rem;
  color: #64748b;
  margin: 0.125rem 0 0;
}

.header-controls {
  display: flex;
  align-items: center;
  gap: 0.75rem;
}

.model-tag {
  font-size: 0.75rem;
  background-color: #f1f5f9;
  color: #334155;
  padding: 0.25rem 0.625rem;
  border-radius: 9999px;
  font-weight: 500;
}

.console-btn-link {
  font-size: 0.75rem;
  color: #2563eb;
  text-decoration: none;
  padding: 0.25rem 0.5rem;
  border: 1px solid #bfdbfe;
  border-radius: 6px;
  background-color: #eff6ff;
  transition: all 0.15s;
}

.console-btn-link:hover {
  background-color: #dbeafe;
}

.close-btn {
  background: none;
  border: none;
  color: #94a3b8;
  cursor: pointer;
  padding: 0.25rem;
  border-radius: 6px;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all 0.15s;
}

.close-btn:hover {
  background-color: #f1f5f9;
  color: #475569;
}

.meta-strip {
  background-color: #f8fafc;
  border-bottom: 1px solid #e2e8f0;
  padding: 0.625rem 1.5rem;
  display: flex;
  align-items: center;
  gap: 1rem;
  font-size: 0.8125rem;
  flex-wrap: wrap;
}

.meta-item {
  display: flex;
  align-items: center;
  gap: 0.5rem;
}

.meta-label {
  color: #64748b;
}

.meta-value {
  color: #1e293b;
  font-weight: 500;
  display: flex;
  align-items: center;
  gap: 0.25rem;
}

.meta-icon {
  color: #64748b;
}

.meta-divider {
  width: 1px;
  height: 14px;
  background-color: #cbd5e1;
}

.ready-badge {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
  background-color: #dcfce7;
  color: #15803d;
  font-size: 0.75rem;
  padding: 0.125rem 0.5rem;
  border-radius: 9999px;
  font-weight: 500;
}

.info-badge {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
  background-color: #e0f2fe;
  color: #0369a1;
  font-size: 0.75rem;
  padding: 0.125rem 0.5rem;
  border-radius: 9999px;
  font-weight: 500;
}

.table-chips {
  display: flex;
  align-items: center;
  gap: 0.375rem;
  flex-wrap: wrap;
}

.table-chip {
  background-color: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 4px;
  padding: 0.125rem 0.375rem;
  font-size: 0.75rem;
  font-family: monospace;
  color: #334155;
}

.col-count {
  color: #64748b;
  font-size: 0.6875rem;
  margin-left: 2px;
}

.alert-banner {
  padding: 0.75rem 1.5rem;
  display: flex;
  align-items: flex-start;
  gap: 0.75rem;
  font-size: 0.8125rem;
  border-bottom: 1px solid transparent;
}

.alert-banner.warning {
  background-color: #fffbeb;
  color: #92400e;
  border-color: #fef3c7;
}

.alert-banner.info {
  background-color: #eff6ff;
  color: #1e40af;
  border-color: #dbeafe;
}

.alert-banner.danger {
  background-color: #fef2f2;
  color: #991b1b;
  border-color: #fee2e2;
  margin-top: 0.75rem;
  border-radius: 6px;
  padding: 0.5rem 0.75rem;
}

.alert-content {
  flex: 1;
}

.alert-title {
  font-weight: 600;
  margin-bottom: 0.125rem;
}

.alert-desc {
  font-size: 0.75rem;
  line-height: 1.4;
}

.alert-meta {
  margin-top: 0.25rem;
  display: flex;
  gap: 0.75rem;
  font-size: 0.6875rem;
  color: #b91c1c;
}

.console-link {
  color: #2563eb;
  text-decoration: underline;
  margin-left: 0.5rem;
}

.modal-body-split {
  flex: 1;
  display: flex;
  overflow: hidden;
  min-height: 480px;
}

.left-col {
  width: 440px;
  border-right: 1px solid #e2e8f0;
  padding: 1.25rem 1.5rem;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.right-col {
  flex: 1;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background-color: #ffffff;
}

.pane-title {
  font-size: 0.875rem;
  font-weight: 600;
  color: #0f172a;
}

.field-block {
  display: flex;
  flex-direction: column;
  gap: 0.375rem;
}

.field-label {
  font-size: 0.75rem;
  font-weight: 500;
  color: #475569;
}

.field-label.required::after {
  content: ' *';
  color: #ef4444;
}

.text-area-input {
  width: 100%;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  padding: 0.5rem 0.75rem;
  font-size: 0.8125rem;
  font-family: inherit;
  color: #0f172a;
  outline: none;
  resize: vertical;
}

.text-area-input:focus,
.field-input:focus {
  border-color: #2563eb;
  box-shadow: 0 0 0 1px #2563eb;
}

.tag-input-row {
  display: flex;
  gap: 0.5rem;
}

.field-input {
  flex: 1;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  padding: 0.375rem 0.625rem;
  font-size: 0.8125rem;
  color: #0f172a;
  outline: none;
}

.tag-list {
  display: flex;
  flex-wrap: wrap;
  gap: 0.375rem;
  margin-top: 0.25rem;
}

.spec-tag {
  background-color: #f1f5f9;
  color: #334155;
  font-size: 0.75rem;
  padding: 0.125rem 0.5rem;
  border-radius: 4px;
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  border: 1px solid #e2e8f0;
}

.tag-del {
  border: none;
  background: none;
  color: #94a3b8;
  cursor: pointer;
  padding: 0;
  font-size: 0.875rem;
  line-height: 1;
}

.tag-del:hover {
  color: #ef4444;
}

.clarification-section {
  background-color: #fffbeb;
  border: 1px solid #fde68a;
  border-radius: 6px;
  padding: 0.75rem;
  display: flex;
  flex-direction: column;
  gap: 0.625rem;
}

.clarify-header {
  display: flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.8125rem;
  font-weight: 600;
  color: #b45309;
}

.question-item {
  display: flex;
  flex-direction: column;
  gap: 0.25rem;
}

.q-text {
  font-size: 0.75rem;
  color: #78350f;
  font-weight: 500;
}

.action-row {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  margin-top: 0.5rem;
  flex-wrap: wrap;
}

.status-indicator {
  display: flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.75rem;
  color: #64748b;
}

.spin {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

.right-header {
  padding: 1rem 1.5rem 0.5rem 1.5rem;
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.preview-status-badges {
  font-size: 0.75rem;
}

.badge-status.ready {
  color: #15803d;
  font-weight: 500;
}

.badge-status.warning {
  color: #b45309;
  font-weight: 500;
}

.badge-status.busy {
  color: #2563eb;
}

.badge-status.empty {
  color: #94a3b8;
}

.preview-nav {
  display: flex;
  border-bottom: 1px solid #e2e8f0;
  padding: 0 1.5rem;
  gap: 1rem;
}

.nav-tab {
  background: none;
  border: none;
  padding: 0.5rem 0.25rem;
  font-size: 0.8125rem;
  color: #64748b;
  cursor: pointer;
  border-bottom: 2px solid transparent;
  font-weight: 500;
  transition: all 0.15s;
}

.nav-tab:hover {
  color: #0f172a;
}

.nav-tab.active {
  color: #2563eb;
  border-bottom-color: #2563eb;
}

.preview-content {
  flex: 1;
  display: flex;
  flex-direction: column;
  overflow-y: auto;
  padding: 1rem 1.5rem;
  gap: 1rem;
}

.code-view {
  background-color: #0f172a;
  border-radius: 8px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

.code-toolbar {
  background-color: #1e293b;
  padding: 0.375rem 0.75rem;
  display: flex;
  justify-content: space-between;
  align-items: center;
  color: #94a3b8;
  font-size: 0.75rem;
}

.code-block {
  margin: 0;
  padding: 0.75rem 1rem;
  color: #f8fafc;
  font-size: 0.8125rem;
  font-family: monospace;
  overflow-x: auto;
  line-height: 1.5;
}

.btn-copy {
  background: none;
  border: 1px solid #334155;
  color: #cbd5e1;
  border-radius: 4px;
  padding: 0.125rem 0.5rem;
  font-size: 0.6875rem;
  cursor: pointer;
  display: flex;
  align-items: center;
  gap: 0.25rem;
}

.btn-copy:hover {
  background-color: #334155;
  color: #ffffff;
}

.table-view {
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  overflow: hidden;
}

.preview-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 0.8125rem;
  text-align: left;
}

.preview-table th {
  background-color: #f8fafc;
  padding: 0.5rem 0.75rem;
  font-weight: 500;
  color: #475569;
  border-bottom: 1px solid #e2e8f0;
}

.preview-table td {
  padding: 0.5rem 0.75rem;
  border-bottom: 1px solid #f1f5f9;
  color: #1e293b;
}

.preview-table.mini th,
.preview-table.mini td {
  padding: 0.375rem 0.5rem;
  font-size: 0.75rem;
}

.font-mono {
  font-family: monospace;
}

.diff-view {
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.diff-card {
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  overflow: hidden;
}

.diff-title {
  background-color: #f8fafc;
  padding: 0.375rem 0.75rem;
  font-size: 0.75rem;
  font-weight: 600;
  color: #334155;
  border-bottom: 1px solid #e2e8f0;
}

.diff-box,
.params-diff-container {
  display: flex;
}

.diff-side {
  flex: 1;
  padding: 0.5rem 0.75rem;
  overflow-x: auto;
}

.diff-side:first-child {
  border-right: 1px solid #e2e8f0;
  background-color: #fafafa;
}

.diff-side.proposal {
  background-color: #f0fdf4;
}

.diff-side-label {
  font-size: 0.6875rem;
  color: #64748b;
  margin-bottom: 0.25rem;
  font-weight: 500;
}

.diff-text {
  margin: 0;
  font-family: monospace;
  font-size: 0.75rem;
  line-height: 1.4;
  white-space: pre-wrap;
  color: #0f172a;
}

.diff-val {
  font-size: 0.8125rem;
  color: #0f172a;
}

.diff-empty {
  font-size: 0.75rem;
  color: #94a3b8;
  font-style: italic;
  padding: 0.5rem 0;
}

.clear-notice {
  color: #15803d;
  font-weight: 500;
}

.summary-section {
  border-top: 1px solid #e2e8f0;
  padding-top: 0.75rem;
  display: flex;
  flex-direction: column;
  gap: 0.5rem;
}

.summary-list {
  font-size: 0.75rem;
  color: #475569;
}

.summary-title {
  font-weight: 600;
  margin-bottom: 0.25rem;
}

.summary-list ul {
  margin: 0;
  padding-left: 1.25rem;
}

.relation-notice {
  font-size: 0.75rem;
  color: #64748b;
}

.preview-empty {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  color: #94a3b8;
  gap: 0.5rem;
}

.empty-icon {
  color: #cbd5e1;
}

.empty-title {
  font-size: 0.875rem;
  font-weight: 600;
  color: #475569;
}

.empty-subtitle {
  font-size: 0.75rem;
}

.modal-footer {
  padding: 0.875rem 1.5rem;
  border-top: 1px solid #e2e8f0;
  display: flex;
  justify-content: space-between;
  align-items: center;
  background-color: #f8fafc;
}

.footer-tip {
  font-size: 0.75rem;
  color: #64748b;
}

.apply-err-text {
  color: #dc2626;
  font-weight: 500;
}

.footer-actions {
  display: flex;
  gap: 0.75rem;
}

.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 0.375rem;
  font-size: 0.8125rem;
  font-weight: 500;
  padding: 0.375rem 0.875rem;
  border-radius: 6px;
  cursor: pointer;
  transition: all 0.15s;
  border: 1px solid transparent;
}

.btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.btn-sm {
  font-size: 0.75rem;
  padding: 0.25rem 0.5rem;
}

.btn-primary {
  background-color: #2563eb;
  color: #ffffff;
}

.btn-primary:hover:not(:disabled) {
  background-color: #1d4ed8;
}

.btn-secondary {
  background-color: #ffffff;
  border-color: #cbd5e1;
  color: #334155;
}

.btn-secondary:hover:not(:disabled) {
  background-color: #f1f5f9;
}

@media (max-width: 900px) {
  .modal-body-split {
    flex-direction: column;
    overflow-y: auto;
  }
  .left-col {
    width: 100%;
    border-right: none;
    border-bottom: 1px solid #e2e8f0;
  }
  .right-col {
    width: 100%;
  }
  .params-diff-container {
    flex-direction: column;
  }
  .diff-side:first-child {
    border-right: none;
    border-bottom: 1px solid #e2e8f0;
  }
}
</style>
