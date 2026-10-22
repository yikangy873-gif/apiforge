<script setup lang="ts">
import { ref, computed, watch, nextTick } from 'vue'
import {
  Sparkles, Send, RefreshCw, Loader2, AlertCircle, CheckCircle2,
  ChevronDown, ChevronRight, FileCode, CornerDownLeft, RotateCcw
} from 'lucide-vue-next'
import type { SqlAgentClarificationQuestion } from '../../api/sqlAgent'
import type { ChatMessage, ChatMessageUser, ChatMessageAssistant } from '../../sqlAgentConversation'
import SqlAgentJsonExamples from './SqlAgentJsonExamples.vue'

const props = defineProps<{
  messages: ChatMessage[]
  businessLogic: string
  inputsList: string[]
  outputsList: string[]
  relationsList: string[]
  requestJson: string
  responseJson: string
  requestError?: string | null
  responseError?: string | null
  isBusy: boolean
  isCreating: boolean
  cancelling: boolean
  taskError: string | null
  taskErrorCode: string | null
  taskRequestId: string | null
  clarificationQuestions?: SqlAgentClarificationQuestion[]
  clarificationAnswers: Record<string, string>
  canGenerate: boolean
  activeTaskStatus?: string
  lastReadyTaskId?: string
  composerText: string
  currentTaskId?: string
  canRetryPending?: boolean
  canRetryPolling?: boolean
}>()

const emit = defineEmits<{
  (e: 'generate', text?: string): void
  (e: 'submitClarification'): void
  (e: 'retryPending'): void
  (e: 'retryPolling'): void
  (e: 'cancel'): void
  (e: 'newConversation'): void
  (e: 'update:requestJson', val: string): void
  (e: 'update:responseJson', val: string): void
  (e: 'update:clarificationAnswer', payload: { id: string; val: string }): void
  (e: 'update:composerText', val: string): void
}>()

/** 任务失败原因已作为助手消息出现在对话里时，不再重复一条红色横幅；带重试按钮的连接类错误仍显示横幅。 */
const showTaskErrorBanner = computed(() => {
  if (!props.taskError) return false
  if (props.canRetryPending || props.canRetryPolling) return true
  const last = props.messages[props.messages.length - 1]
  return !(last?.role === 'assistant' && (last as ChatMessageAssistant).status === 'failed' && last.content === props.taskError)
})

const isComposing = ref(false)
const showRequirements = ref(false)
const showRequestCard = ref(false)
const showResponseCard = ref(false)
const transcriptRef = ref<HTMLElement | null>(null)

// Auto scroll chat transcript on new messages
watch(
  () => props.messages.length,
  async () => {
    await nextTick()
    if (transcriptRef.value) {
      transcriptRef.value.scrollTop = transcriptRef.value.scrollHeight
    }
  }
)

function handleKeyDown(e: KeyboardEvent) {
  if (e.isComposing || isComposing.value) {
    return
  }

  if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
    e.preventDefault()
    handleGenerate()
  }
}

function handleGenerate() {
  if (!props.canGenerate || props.isBusy || props.cancelling) {
    return
  }
  const text = props.composerText.trim()
  emit('generate', text)
}

function handleApplySuggestion(action: string) {
  emit('update:composerText', action)
}

function handleRetry() {
  if (props.canRetryPending) {
    emit('retryPending')
  } else if (props.canRetryPolling) {
    emit('retryPolling')
  }
}

const statusText = computed(() => {
  switch (props.activeTaskStatus) {
    case 'queued':
      return '正在排队等待处理…'
    case 'preparing_context':
      return '正在读取真实表结构与配置…'
    case 'understanding':
      return '正在理解需求…'
    case 'generating':
      return '正在生成配置…'
    case 'validating':
      return '正在校验配置…'
    default:
      return '处理中…'
  }
})

function getDisplayChangeSummary(msg: ChatMessageAssistant): string[] {
  const summary = msg.proposal?.changeSummary
  if (!summary || !summary.length) return []
  const content = msg.content || ''
  const seen = new Set<string>()
  const result: string[] = []
  for (const raw of summary) {
    const item = typeof raw === 'string' ? raw.trim() : ''
    if (!item) continue
    if (seen.has(item)) continue
    seen.add(item)
    if (!content.includes(item)) {
      result.push(item)
    }
  }
  return result
}
</script>

<template>
  <div class="chat-pane-root">
    <!-- Top Collapsible Current Requirements Strip -->
    <div class="requirements-summary-bar">
      <button
        type="button"
        class="req-toggle-btn"
        :aria-expanded="showRequirements"
        @click="showRequirements = !showRequirements"
      >
        <ChevronDown v-if="showRequirements" :size="14" />
        <ChevronRight v-else :size="14" />
        <span class="req-title">当前需求</span>
        <span v-if="businessLogic" class="req-preview-text">
          · {{ businessLogic.slice(0, 30) }}{{ businessLogic.length > 30 ? '...' : '' }}
        </span>
        <span v-else class="req-preview-empty">· 尚未提交业务需求</span>
      </button>

      <div v-if="showRequirements" class="req-details-content">
        <div v-if="businessLogic" class="req-item">
          <span class="req-label">业务逻辑:</span>
          <span class="req-val">{{ businessLogic }}</span>
        </div>
        <div v-if="inputsList.length" class="req-item">
          <span class="req-label">入参说明:</span>
          <div class="tag-row">
            <span v-for="(item, idx) in inputsList" :key="idx" class="spec-tag">{{ item }}</span>
          </div>
        </div>
        <div v-if="outputsList.length" class="req-item">
          <span class="req-label">出参说明:</span>
          <div class="tag-row">
            <span v-for="(item, idx) in outputsList" :key="idx" class="spec-tag">{{ item }}</span>
          </div>
        </div>
        <div v-if="relationsList.length" class="req-item">
          <span class="req-label">表关联说明:</span>
          <div class="tag-row">
            <span v-for="(item, idx) in relationsList" :key="idx" class="spec-tag">{{ item }}</span>
          </div>
        </div>
      </div>
    </div>

    <!-- Chat Messages Transcript -->
    <div ref="transcriptRef" class="chat-transcript">
      <!-- Empty state when no conversation yet -->
      <div v-if="!messages.length" class="chat-empty-intro">
        <div class="empty-icon-wrap">
          <Sparkles :size="28" />
        </div>
        <h3 class="empty-title">选好数据表，用对话生成 SQL</h3>
        <p class="empty-desc">
          在下方描述查询需求，或粘贴请求/返回 JSON 示例。SQL Agent 将基于真实表结构为你生成配置。支持单表或 2–3 表 INNER 等值关联查询，返回示例支持平面单对象（0 条为 null、1 条为对象、多条报错）或单行数组，兼容保留原根数组。缺少机构字段所需表会由后端明确追问补选，不支持的查询会明确提示。生成后请预览并手动应用到草稿进行测试。
        </p>
      </div>

      <!-- Messages list -->
      <div v-for="msg in messages" :key="msg.id" class="message-wrapper" :class="`message-${msg.role}`">
        <!-- User Message -->
        <template v-if="msg.role === 'user'">
          <div class="avatar user-avatar">我</div>
          <div class="message-content user-bubble">
            <div class="message-text">{{ (msg as ChatMessageUser).content }}</div>

            <!-- Attached example cards if provided in this turn -->
            <div
              v-if="(msg as ChatMessageUser).examples?.requestJson || (msg as ChatMessageUser).examples?.responseJson"
              class="message-attachments"
            >
              <div v-if="(msg as ChatMessageUser).examples?.requestJson" class="attachment-chip">
                <FileCode :size="12" />
                <span>请求 JSON: {{ (msg as ChatMessageUser).examples?.requestJson }}</span>
              </div>
              <div v-if="(msg as ChatMessageUser).examples?.responseJson" class="attachment-chip">
                <FileCode :size="12" />
                <span>返回 JSON: {{ (msg as ChatMessageUser).examples?.responseJson }}</span>
              </div>
            </div>
          </div>
        </template>

        <!-- Assistant Message -->
        <template v-else-if="msg.role === 'assistant'">
          <div class="avatar assistant-avatar">
            <Sparkles :size="16" />
          </div>
          <div class="message-content assistant-bubble">
            <div class="message-text">{{ (msg as ChatMessageAssistant).content }}</div>

            <!-- Result Change Summary -->
            <div
              v-if="getDisplayChangeSummary(msg as ChatMessageAssistant).length"
              class="proposal-summary-card"
            >
              <div class="summary-card-title">结果摘要</div>
              <ul class="summary-card-list">
                <li
                  v-for="(item, idx) in getDisplayChangeSummary(msg as ChatMessageAssistant)"
                  :key="idx"
                  class="summary-card-item"
                >
                  {{ item }}
                </li>
              </ul>
            </div>

            <!-- Clarification Questions in message -->
            <div
              v-if="(msg as ChatMessageAssistant).status === 'needs_clarification' && (msg as ChatMessageAssistant).questions?.length"
              class="clarification-card"
              :class="{ 'clarification-card-readonly': (msg as ChatMessageAssistant).taskId !== currentTaskId || (msg as ChatMessageAssistant).answeredQuestions }"
            >
              <div class="clarification-header">
                <AlertCircle :size="14" />
                <span>{{ (msg as ChatMessageAssistant).taskId === currentTaskId && !(msg as ChatMessageAssistant).answeredQuestions ? '需求追问与规则澄清' : '历史规则澄清（只读）' }}</span>
              </div>
              <div
                v-for="q in (msg as ChatMessageAssistant).questions"
                :key="q.id"
                class="clarification-item"
              >
                <label :for="'q-input-' + q.id" class="q-label">{{ q.text || q.question }}</label>
                <input
                  v-if="(msg as ChatMessageAssistant).taskId === currentTaskId && !(msg as ChatMessageAssistant).answeredQuestions"
                  :id="'q-input-' + q.id"
                  :value="clarificationAnswers[q.id] || ''"
                  type="text"
                  class="clarification-input"
                  placeholder="填写说明以明确需求…"
                  :disabled="isBusy || cancelling"
                  @input="emit('update:clarificationAnswer', { id: q.id, val: ($event.target as HTMLInputElement).value })"
                />
                <div
                  v-else-if="(msg as ChatMessageAssistant).answeredQuestions?.[q.id]"
                  class="clarification-answered-text"
                >{{ (msg as ChatMessageAssistant).answeredQuestions?.[q.id] }}</div>
              </div>

              <div
                v-if="(msg as ChatMessageAssistant).taskId === currentTaskId && !(msg as ChatMessageAssistant).answeredQuestions"
                class="clarification-actions"
              >
                <button
                  type="button"
                  class="btn-primary-sm"
                  :disabled="isBusy || cancelling"
                  @click="emit('submitClarification')"
                >
                  <Send :size="12" /> 提交回答并继续
                </button>
              </div>
            </div>

            <!-- Suggested Action Chips -->
            <div
              v-if="(msg as ChatMessageAssistant).suggestedActions?.length"
              class="suggested-chips"
            >
              <button
                v-for="(act, idx) in (msg as ChatMessageAssistant).suggestedActions"
                :key="idx"
                type="button"
                class="suggest-chip"
                @click="handleApplySuggestion(act)"
              >
                {{ act }}
              </button>
            </div>
          </div>
        </template>

        <!-- System Message -->
        <template v-else-if="msg.role === 'system'">
          <div class="system-message" :class="msg.level">
            <span>{{ msg.content }}</span>
          </div>
        </template>
      </div>

      <!-- Active in-progress spinner banner -->
      <div v-if="isBusy" class="generation-progress-box">
        <Loader2 :size="16" class="spin" />
        <span class="progress-text">{{ statusText }}</span>
        <button
          type="button"
          class="btn-cancel-task"
          :disabled="cancelling"
          @click="emit('cancel')"
        >
          {{ cancelling ? '取消中...' : (isCreating ? '停止等待' : '停止生成') }}
        </button>
      </div>

      <!-- Task Error Banner -->
      <div v-if="showTaskErrorBanner" class="task-error-box" role="alert">
        <AlertCircle :size="16" />
        <div class="error-info">
          <div class="error-text">{{ taskError }}</div>
          <div v-if="taskErrorCode || taskRequestId" class="error-meta">
            <span v-if="taskErrorCode">代码: {{ taskErrorCode }}</span>
            <span v-if="taskRequestId">请求ID: {{ taskRequestId }}</span>
          </div>
        </div>
        <div v-if="canRetryPending || canRetryPolling" class="error-actions">
          <button
            type="button"
            class="btn-retry"
            @click="handleRetry"
          >
            <RefreshCw :size="12" />
            <span>{{ canRetryPending ? '重试发起' : '重试查询' }}</span>
          </button>
        </div>
      </div>
    </div>

    <!-- Editable JSON Examples Cards -->
    <SqlAgentJsonExamples
      :request-json="requestJson"
      :response-json="responseJson"
      :request-error="requestError"
      :response-error="responseError"
      :show-request-card="showRequestCard"
      :show-response-card="showResponseCard"
      :disabled="isBusy || cancelling"
      @update:request-json="emit('update:requestJson', $event)"
      @update:response-json="emit('update:responseJson', $event)"
      @update:show-request-card="showRequestCard = $event"
      @update:show-response-card="showResponseCard = $event"
    />

    <!-- Bottom Composer Area -->
    <div class="composer-container">
      <!-- Composer Toolbar -->
      <div class="composer-toolbar">
        <div class="toolbar-left">
          <button
            type="button"
            class="chip-tool-btn"
            :class="{ active: showRequestCard }"
            @click="showRequestCard = !showRequestCard"
          >
            + 请求 JSON
          </button>
          <button
            type="button"
            class="chip-tool-btn"
            :class="{ active: showResponseCard }"
            @click="showResponseCard = !showResponseCard"
          >
            + 返回 JSON
          </button>
        </div>
        <div class="toolbar-right">
          <button
            type="button"
            class="tool-text-btn"
            title="开启新对话（不清除工作台草稿与选表）"
            @click="emit('newConversation')"
          >
            <RotateCcw :size="12" />
            <span>新对话</span>
          </button>
        </div>
      </div>

      <!-- Textarea Input and Send Button -->
      <div class="composer-input-wrapper">
        <textarea
          id="sql-agent-chat-composer"
          :value="composerText"
          class="composer-textarea"
          rows="3"
          placeholder="描述单表或 2–3 表 INNER 等值关联查询，或粘贴请求/返回 JSON 示例（平面单对象或单行数组）"
          :disabled="isBusy || cancelling"
          @compositionstart="isComposing = true"
          @compositionend="isComposing = false"
          @input="emit('update:composerText', ($event.target as HTMLTextAreaElement).value)"
          @keydown="handleKeyDown"
        />

        <div class="composer-actions">
          <span class="shortcut-tip">
            <CornerDownLeft :size="11" />
            <span>Ctrl/Cmd+Enter 生成 SQL</span>
          </span>
          <button
            type="button"
            class="btn-generate-sql"
            :disabled="!canGenerate || isBusy || cancelling"
            title="生成 SQL 及配置"
            @click="handleGenerate"
          >
            <Sparkles :size="14" />
            <span>生成 SQL</span>
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.chat-pane-root {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background-color: #ffffff;
  font-family: inherit;
  font-size: 12.5px;
  color: #0f172a;
}

/* Requirements Summary Strip */
.requirements-summary-bar {
  border-bottom: 1px solid #e2e8f0;
  background-color: #f8fafc;
  padding: 8px 12px;
}

.req-toggle-btn {
  display: flex;
  align-items: center;
  gap: 6px;
  background: none;
  border: none;
  font-size: 12px;
  color: #334155;
  cursor: pointer;
  padding: 0;
  width: 100%;
  text-align: left;
  font-family: inherit;
}

.req-title {
  font-weight: 600;
  color: #0f172a;
  font-size: 13px;
}

.req-preview-text {
  color: #64748b;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.req-preview-empty {
  color: #94a3b8;
}

.req-details-content {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed #cbd5e1;
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12px;
}

.req-item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.req-label {
  color: #64748b;
  font-weight: 500;
  flex-shrink: 0;
}

.req-val {
  color: #0f172a;
}

.tag-row {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.spec-tag {
  background-color: #e2e8f0;
  color: #334155;
  padding: 2px 6px;
  border-radius: 4px;
  font-size: 11px;
}

/* Chat Transcript */
.chat-transcript {
  flex: 1;
  overflow-y: auto;
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.chat-empty-intro {
  margin: auto;
  text-align: center;
  max-width: 360px;
  padding: 28px 16px;
}

.empty-icon-wrap {
  width: 48px;
  height: 48px;
  border-radius: 12px;
  background: #eff6ff;
  color: #2563eb;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 10px;
}

.empty-title {
  font-size: 13px;
  font-weight: 600;
  color: #0f172a;
  margin: 0 0 6px 0;
}

.empty-desc {
  font-size: 12px;
  color: #64748b;
  line-height: 1.5;
  margin: 0;
}

/* Messages */
.message-wrapper {
  display: flex;
  gap: 10px;
  max-width: 88%;
}

.message-wrapper.message-user {
  align-self: flex-end;
  flex-direction: row-reverse;
}

.message-wrapper.message-assistant {
  align-self: flex-start;
}

.message-wrapper.message-system {
  align-self: center;
  max-width: 100%;
}

.avatar {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  font-weight: 600;
  flex-shrink: 0;
}

.user-avatar {
  background-color: #2563eb;
  color: #ffffff;
}

.assistant-avatar {
  background: linear-gradient(135deg, #3b82f6, #60a5fa);
  color: #ffffff;
}

.message-content {
  min-width: 0;
  max-width: 100%;
  padding: 8px 12px;
  border-radius: 10px;
  font-size: 12.5px;
  line-height: 1.5;
  box-sizing: border-box;
}

.user-bubble {
  background-color: #2563eb;
  color: #ffffff;
  border-bottom-right-radius: 2px;
}

.assistant-bubble {
  background-color: #f1f5f9;
  color: #0f172a;
  border-bottom-left-radius: 2px;
}

.message-text {
  word-break: break-word;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

/* Proposal result change summary card */
.proposal-summary-card {
  margin-top: 8px;
  padding: 8px 12px;
  background-color: #f8fafc;
  border: 1px solid #e2e8f0;
  border-left: 3px solid #3b82f6;
  border-radius: 6px;
}

.summary-card-title {
  font-size: 11.5px;
  font-weight: 600;
  color: #334155;
  margin-bottom: 4px;
}

.summary-card-list {
  margin: 0;
  padding-left: 16px;
  font-size: 12px;
  color: #475569;
}

.summary-card-item {
  line-height: 1.5;
}

.message-attachments {
  margin-top: 6px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
  max-width: 100%;
}

.attachment-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  background-color: rgba(255, 255, 255, 0.2);
  padding: 2px 6px;
  border-radius: 4px;
  max-width: 100%;
  box-sizing: border-box;
}

.attachment-chip span {
  word-break: break-all;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
  min-width: 0;
}

.attachment-chip :deep(svg),
.attachment-chip svg {
  flex-shrink: 0;
}

.system-message {
  font-size: 12px;
  color: #64748b;
  background-color: #f1f5f9;
  border-radius: 6px;
  padding: 4px 10px;
  text-align: center;
  word-break: break-word;
  overflow-wrap: anywhere;
}

.system-message.warning {
  background-color: #fffbeb;
  color: #b45309;
}

.system-message.error {
  background-color: #fef2f2;
  color: #b91c1c;
}

/* Clarification Card */
.clarification-card {
  margin-top: 10px;
  padding: 10px 12px;
  border: 1px solid #bfdbfe;
  border-radius: 6px;
  background-color: #ffffff;
}

.clarification-header {
  display: flex;
  align-items: center;
  gap: 6px;
  font-weight: 600;
  color: #1d4ed8;
  font-size: 12px;
  margin-bottom: 8px;
}

.clarification-item {
  margin-bottom: 8px;
}

.q-label {
  display: block;
  font-size: 12px;
  font-weight: 500;
  color: #334155;
  margin-bottom: 4px;
}

.clarification-input {
  width: 100%;
  font-size: 12.5px;
  font-family: inherit;
  padding: 6px 8px;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  box-sizing: border-box;
}

.clarification-answered-text {
  font-size: 12.5px;
  color: #334155;
  background-color: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 4px;
  padding: 6px 8px;
  white-space: pre-wrap;
  word-break: break-word;
  overflow-wrap: anywhere;
}

.clarification-answered-text:empty {
  display: none;
}

.clarification-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: 8px;
}

.btn-primary-sm {
  background-color: #2563eb;
  color: #ffffff;
  border: none;
  border-radius: 4px;
  padding: 4px 10px;
  font-size: 12px;
  font-weight: 500;
  font-family: inherit;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
}

.btn-primary-sm:hover:not(:disabled) {
  background-color: #1d4ed8;
}

/* Suggested chips */
.suggested-chips {
  margin-top: 8px;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.suggest-chip {
  background-color: #ffffff;
  border: 1px solid #cbd5e1;
  color: #2563eb;
  font-size: 12px;
  font-family: inherit;
  padding: 3px 8px;
  border-radius: 12px;
  cursor: pointer;
  transition: all 0.15s ease;
}

.suggest-chip:hover {
  background-color: #eff6ff;
  border-color: #93c5fd;
}

/* Progress Box */
.generation-progress-box {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  background-color: #eff6ff;
  border: 1px solid #bfdbfe;
  border-radius: 8px;
  font-size: 12.5px;
  color: #1e40af;
}

.spin {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

.progress-text {
  flex: 1;
}

.btn-cancel-task {
  font-size: 12px;
  font-family: inherit;
  background: none;
  border: 1px solid #93c5fd;
  color: #1d4ed8;
  padding: 3px 8px;
  border-radius: 4px;
  cursor: pointer;
}

.btn-cancel-task:hover:not(:disabled) {
  background-color: #dbeafe;
}

/* Error Box */
.task-error-box {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 8px 12px;
  background-color: #fef2f2;
  border: 1px solid #fecaca;
  border-radius: 8px;
  font-size: 12.5px;
  color: #991b1b;
}

.error-info {
  flex: 1;
}

.error-text {
  font-weight: 500;
}

.error-meta {
  margin-top: 4px;
  font-size: 11px;
  color: #b91c1c;
  display: flex;
  gap: 10px;
}

.btn-retry {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  font-family: inherit;
  background-color: #ffffff;
  border: 1px solid #f87171;
  color: #b91c1c;
  padding: 3px 8px;
  border-radius: 4px;
  cursor: pointer;
}

/* Composer Container */
.composer-container {
  border-top: 1px solid #e2e8f0;
  padding: 10px 12px;
  background-color: #ffffff;
}

.composer-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 6px;
}

.toolbar-left {
  display: flex;
  gap: 6px;
}

.chip-tool-btn {
  background-color: #f1f5f9;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  color: #475569;
  font-size: 12px;
  font-family: inherit;
  padding: 2px 6px;
  cursor: pointer;
}

.chip-tool-btn.active {
  background-color: #eff6ff;
  border-color: #3b82f6;
  color: #1d4ed8;
}

.tool-text-btn {
  background: none;
  border: none;
  color: #64748b;
  font-size: 12px;
  font-family: inherit;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
  padding: 2px 4px;
}

.tool-text-btn:hover {
  color: #0f172a;
}

.composer-input-wrapper {
  position: relative;
  display: flex;
  flex-direction: column;
}

.composer-textarea {
  width: 100%;
  font-size: 12.5px;
  font-family: inherit;
  line-height: 1.5;
  color: #0f172a;
  padding: 8px 10px;
  padding-bottom: 30px;
  border: 1px solid #cbd5e1;
  border-radius: 8px;
  outline: none;
  resize: vertical;
  box-sizing: border-box;
}

.composer-textarea:focus {
  border-color: #3b82f6;
  box-shadow: 0 0 0 2px rgba(59, 130, 246, 0.15);
}

.composer-actions {
  position: absolute;
  bottom: 6px;
  right: 8px;
  display: flex;
  align-items: center;
  gap: 8px;
}

.shortcut-tip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  color: #94a3b8;
}

.btn-generate-sql {
  background: linear-gradient(135deg, #2563eb, #1d4ed8);
  color: #ffffff;
  border: none;
  border-radius: 6px;
  padding: 4px 14px;
  font-size: 12px;
  font-weight: 500;
  font-family: inherit;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
  transition: opacity 0.15s ease, background 0.15s ease;
}

.btn-generate-sql:hover:not(:disabled) {
  background: linear-gradient(135deg, #1d4ed8, #1e40af);
}

.btn-generate-sql:disabled {
  background: #cbd5e1;
  color: #ffffff;
  cursor: not-allowed;
}
</style>
