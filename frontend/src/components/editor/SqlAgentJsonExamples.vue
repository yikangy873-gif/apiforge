<script setup lang="ts">
import { computed } from 'vue'
import { FileCode, X, AlertCircle, CheckCircle2 } from 'lucide-vue-next'

const props = defineProps<{
  requestJson: string
  responseJson: string
  requestError?: string | null
  responseError?: string | null
  showRequestCard: boolean
  showResponseCard: boolean
  disabled?: boolean
}>()

const emit = defineEmits<{
  (e: 'update:requestJson', value: string): void
  (e: 'update:responseJson', value: string): void
  (e: 'update:showRequestCard', value: boolean): void
  (e: 'update:showResponseCard', value: boolean): void
}>()

function handleClearRequest() {
  emit('update:requestJson', '')
}

function handleClearResponse() {
  emit('update:responseJson', '')
}

function handleCloseRequest() {
  emit('update:showRequestCard', false)
}

function handleCloseResponse() {
  emit('update:showResponseCard', false)
}
</script>

<template>
  <div
    v-if="showRequestCard || showResponseCard"
    class="examples-container"
    :class="{ 'two-cards': showRequestCard && showResponseCard }"
  >
    <!-- Request JSON Card -->
    <div v-if="showRequestCard" class="example-card" :class="{ 'has-error': !!requestError }">
      <div class="card-header">
        <div class="header-left">
          <FileCode :size="14" class="card-icon" />
          <span class="card-title">请求 JSON</span>
          <span v-if="requestJson.trim() && !requestError" class="status-badge valid">
            <CheckCircle2 :size="11" /> 格式正确
          </span>
          <span v-else-if="requestError" class="status-badge invalid">
            <AlertCircle :size="11" /> 需修正
          </span>
        </div>
        <div class="header-actions">
          <button
            v-if="requestJson.trim()"
            type="button"
            class="text-btn"
            :disabled="disabled"
            @click="handleClearRequest"
          >
            清空
          </button>
          <button
            type="button"
            class="icon-btn"
            title="收起请求 JSON 卡片"
            :disabled="disabled"
            @click="handleCloseRequest"
          >
            <X :size="13" />
          </button>
        </div>
      </div>
      <div class="card-body">
        <textarea
          id="sql-agent-request-json-input"
          :value="requestJson"
          class="json-textarea"
          rows="4"
          placeholder='粘贴或输入请求示例 JSON，如 {"staffName": "XX"}'
          :disabled="disabled"
          @input="emit('update:requestJson', ($event.target as HTMLTextAreaElement).value)"
        />
        <div v-if="requestError" class="error-msg" role="alert">
          <AlertCircle :size="12" />
          <span>{{ requestError }}</span>
        </div>
      </div>
    </div>

    <!-- Response JSON Card -->
    <div v-if="showResponseCard" class="example-card" :class="{ 'has-error': !!responseError }">
      <div class="card-header">
        <div class="header-left">
          <FileCode :size="14" class="card-icon" />
          <span class="card-title">返回 JSON（示例）</span>
          <span v-if="responseJson.trim() && !responseError" class="status-badge valid">
            <CheckCircle2 :size="11" /> 格式正确
          </span>
          <span v-else-if="responseError" class="status-badge invalid">
            <AlertCircle :size="11" /> 需修正
          </span>
        </div>
        <div class="header-actions">
          <button
            v-if="responseJson.trim()"
            type="button"
            class="text-btn"
            :disabled="disabled"
            @click="handleClearResponse"
          >
            清空
          </button>
          <button
            type="button"
            class="icon-btn"
            title="收起返回 JSON 卡片"
            :disabled="disabled"
            @click="handleCloseResponse"
          >
            <X :size="13" />
          </button>
        </div>
      </div>
      <div class="card-body">
        <textarea
          id="sql-agent-response-json-input"
          :value="responseJson"
          class="json-textarea"
          rows="4"
          placeholder='粘贴或输入目标返回字段示例（对象或对象数组）'
          :disabled="disabled"
          @input="emit('update:responseJson', ($event.target as HTMLTextAreaElement).value)"
        />
        <div v-if="responseError" class="error-msg" role="alert">
          <AlertCircle :size="12" />
          <span>{{ responseError }}</span>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.examples-container {
  display: grid;
  grid-template-columns: 1fr;
  gap: 0.75rem;
  margin-bottom: 0.75rem;
  padding: 0 1rem;
  min-width: 0;
  max-width: 100%;
}

.examples-container.two-cards {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}

@media (max-width: 640px) {
  .examples-container.two-cards {
    grid-template-columns: 1fr;
  }
}

.example-card {
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  background-color: #f8fafc;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  min-width: 0;
  max-width: 100%;
}

.example-card.has-error {
  border-color: #fca5a5;
  background-color: #fffaf0;
}

.card-header {
  padding: 0.5rem 0.75rem;
  background-color: #f1f5f9;
  border-bottom: 1px solid #e2e8f0;
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.header-left {
  display: flex;
  align-items: center;
  gap: 0.5rem;
}

.card-icon {
  color: #3b82f6;
}

.card-title {
  font-size: 0.75rem;
  font-weight: 600;
  color: #1e293b;
}

.status-badge {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
  font-size: 0.6875rem;
  padding: 0.125rem 0.375rem;
  border-radius: 4px;
}

.status-badge.valid {
  background-color: #ecfdf5;
  color: #059669;
}

.status-badge.invalid {
  background-color: #fef2f2;
  color: #dc2626;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 0.375rem;
}

.text-btn {
  font-size: 0.6875rem;
  color: #64748b;
  background: none;
  border: none;
  cursor: pointer;
  padding: 0.125rem 0.25rem;
}

.text-btn:hover:not(:disabled) {
  color: #1e293b;
}

.icon-btn {
  background: none;
  border: none;
  color: #64748b;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 0.125rem;
  border-radius: 4px;
}

.icon-btn:hover:not(:disabled) {
  color: #0f172a;
  background-color: #e2e8f0;
}

.card-body {
  padding: 0.5rem 0.75rem;
  display: flex;
  flex-direction: column;
  gap: 0.375rem;
}

.json-textarea {
  width: 100%;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 0.75rem;
  line-height: 1.4;
  color: #0f172a;
  background-color: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  padding: 0.375rem 0.5rem;
  resize: vertical;
  outline: none;
  box-sizing: border-box;
}

.json-textarea:focus {
  border-color: #3b82f6;
  box-shadow: 0 0 0 2px rgba(59, 130, 246, 0.15);
}

.error-msg {
  display: flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.6875rem;
  color: #dc2626;
  line-height: 1.3;
}
</style>
