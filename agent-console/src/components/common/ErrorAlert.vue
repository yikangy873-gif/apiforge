<script setup lang="ts">
import { computed } from 'vue'
import { ApiError } from '@/types/api'

const props = defineProps<{
  error: unknown
  title?: string
}>()

const emit = defineEmits<{
  (e: 'dismiss'): void
}>()

const parsedError = computed(() => {
  if (!props.error) return null

  if (props.error instanceof ApiError) {
    return {
      status: props.error.status,
      code: props.error.code,
      message: props.error.message,
      requestId: props.error.requestId
    }
  }

  if (typeof props.error === 'object' && props.error !== null) {
    const errObj = props.error as Record<string, unknown>
    return {
      status: (errObj.status as number) || 500,
      code: String(errObj.code || 'UNKNOWN_ERROR'),
      message: String(errObj.message || '发生未知错误'),
      requestId: errObj.requestId ? String(errObj.requestId) : ''
    }
  }

  return {
    status: 500,
    code: 'ERROR',
    message: String(props.error),
    requestId: ''
  }
})
</script>

<template>
  <div v-if="parsedError" class="error-alert" role="alert">
    <div class="error-icon">⚠️</div>
    <div class="error-content">
      <div class="error-title">
        {{ title || '操作失败' }}
        <span class="error-badge">[{{ parsedError.code }}]</span>
      </div>
      <div class="error-message">{{ parsedError.message }}</div>
      <div v-if="parsedError.requestId" class="error-meta">
        Request ID: <code>{{ parsedError.requestId }}</code>
      </div>
    </div>
    <button
      type="button"
      class="dismiss-btn"
      aria-label="关闭错误提示"
      @click="emit('dismiss')"
    >
      ✕
    </button>
  </div>
</template>

<style scoped>
.error-alert {
  display: flex;
  align-items: flex-start;
  gap: 0.75rem;
  background-color: var(--color-danger-bg);
  border: 1px solid #fecaca;
  border-radius: var(--radius-md);
  padding: 0.875rem 1rem;
  margin-bottom: 1rem;
}

.error-icon {
  font-size: 1.125rem;
  line-height: 1;
}

.error-content {
  flex: 1;
}

.error-title {
  font-size: 0.875rem;
  font-weight: 600;
  color: var(--color-danger);
  display: flex;
  align-items: center;
  gap: 0.5rem;
}

.error-badge {
  font-size: 0.75rem;
  font-family: monospace;
  background-color: #fee2e2;
  padding: 0.05rem 0.35rem;
  border-radius: var(--radius-sm);
}

.error-message {
  font-size: 0.8125rem;
  color: #991b1b;
  margin-top: 0.25rem;
  word-break: break-word;
}

.error-meta {
  font-size: 0.75rem;
  color: #b91c1c;
  margin-top: 0.375rem;
}

.error-meta code {
  font-family: monospace;
  background-color: #fee2e2;
  padding: 0.1rem 0.25rem;
  border-radius: var(--radius-sm);
}

.dismiss-btn {
  background: none;
  border: none;
  color: #991b1b;
  cursor: pointer;
  padding: 0.25rem;
  font-size: 0.875rem;
  line-height: 1;
  opacity: 0.7;
}

.dismiss-btn:hover {
  opacity: 1;
}
</style>
