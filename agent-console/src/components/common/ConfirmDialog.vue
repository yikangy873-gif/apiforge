<script setup lang="ts">
import { ref, toRef } from 'vue'
import { useDialogFocus } from '@/utils/dialog'
import ErrorAlert from './ErrorAlert.vue'

const props = withDefaults(
  defineProps<{
    open: boolean
    title: string
    message: string
    confirmText?: string
    cancelText?: string
    danger?: boolean
    loading?: boolean
    error?: unknown
  }>(),
  {
    confirmText: '确定',
    cancelText: '取消',
    danger: false,
    loading: false,
    error: undefined
  }
)

const emit = defineEmits<{
  (e: 'confirm'): void
  (e: 'cancel'): void
  (e: 'clearError'): void
}>()

const dialogRef = ref<HTMLElement | null>(null)

useDialogFocus({
  open: toRef(props, 'open'),
  dialogRef,
  isBusy: () => props.loading,
  onEscape: () => {
    if (!props.loading) {
      emit('cancel')
    }
  }
})
</script>

<template>
  <div
    v-if="open"
    class="modal-backdrop"
    @click.self="!loading && emit('cancel')"
  >
    <div
      ref="dialogRef"
      class="modal-dialog"
      role="dialog"
      aria-modal="true"
      aria-labelledby="confirm-dialog-title"
    >
      <div class="modal-header">
        <h3 id="confirm-dialog-title" class="modal-title">{{ title }}</h3>
      </div>
      <div class="modal-body">
        <ErrorAlert
          v-if="error"
          :error="error"
          @dismiss="emit('clearError')"
        />
        <p class="modal-message">{{ message }}</p>
      </div>
      <div class="modal-footer">
        <button
          type="button"
          class="btn btn-secondary"
          :disabled="loading"
          @click="emit('cancel')"
        >
          {{ cancelText }}
        </button>
        <button
          type="button"
          :class="['btn', danger ? 'btn-danger' : 'btn-primary']"
          :disabled="loading"
          @click="emit('confirm')"
        >
          <span v-if="loading">处理中...</span>
          <span v-else>{{ confirmText }}</span>
        </button>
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
  z-index: 1050;
  padding: 1rem;
}

.modal-dialog {
  background-color: #ffffff;
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lg);
  width: 100%;
  max-width: 440px;
  overflow: hidden;
  outline: none;
}

.modal-header {
  padding: 1.25rem 1.5rem 0.5rem;
}

.modal-title {
  font-size: 1.125rem;
  font-weight: 600;
  color: var(--color-text-main);
}

.modal-body {
  padding: 0.75rem 1.5rem 1.25rem;
}

.modal-message {
  font-size: 0.875rem;
  color: var(--color-text-sub);
  line-height: 1.5;
  white-space: pre-line;
}

.modal-footer {
  padding: 0.75rem 1.5rem 1.25rem;
  display: flex;
  justify-content: flex-end;
  gap: 0.75rem;
  background-color: #f8fafc;
  border-top: 1px solid var(--color-border);
}
</style>
