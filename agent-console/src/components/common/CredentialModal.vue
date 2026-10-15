<script setup lang="ts">
import { ref, toRef } from 'vue'
import { useDialogFocus } from '@/utils/dialog'

const props = defineProps<{
  open: boolean
  title?: string
  clientName: string
  credential: string
}>()

const emit = defineEmits<{
  (e: 'close'): void
}>()

const dialogRef = ref<HTMLElement | null>(null)
const copyStatus = ref<'idle' | 'success' | 'failed'>('idle')
const copyErrorMsg = ref('')

useDialogFocus({
  open: toRef(props, 'open'),
  dialogRef,
  onEscape: () => {
    emit('close')
  }
})

async function handleCopy() {
  if (!props.credential) return
  copyErrorMsg.value = ''

  try {
    if (navigator?.clipboard?.writeText) {
      await navigator.clipboard.writeText(props.credential)
      copyStatus.value = 'success'
      setTimeout(() => {
        copyStatus.value = 'idle'
      }, 2000)
      return
    }

    // Fallback using execCommand
    const textArea = document.createElement('textarea')
    textArea.value = props.credential
    textArea.style.position = 'fixed'
    textArea.style.opacity = '0'
    document.body.appendChild(textArea)
    textArea.focus()
    textArea.select()
    const successful = document.execCommand('copy')
    document.body.removeChild(textArea)

    if (successful) {
      copyStatus.value = 'success'
      setTimeout(() => {
        copyStatus.value = 'idle'
      }, 2000)
    } else {
      copyStatus.value = 'failed'
      copyErrorMsg.value = '浏览器自动复制未成功，请手动选中上方代码框内容复制'
    }
  } catch {
    copyStatus.value = 'failed'
    copyErrorMsg.value = '浏览器限制剪贴板访问，请手动选中上方代码框内容复制'
  }
}
</script>

<template>
  <div
    v-if="open"
    class="modal-backdrop"
    @click.self="emit('close')"
  >
    <div
      ref="dialogRef"
      class="modal-dialog"
      role="dialog"
      aria-modal="true"
      aria-labelledby="credential-modal-title"
    >
      <div class="modal-header">
        <h3 id="credential-modal-title" class="modal-title">
          {{ title || '接入系统凭据已生成' }}
        </h3>
      </div>
      <div class="modal-body">
        <p class="desc">
          已为接入系统 <strong>{{ clientName }}</strong> 生成新凭据：
        </p>

        <div class="credential-box">
          <code class="credential-text">{{ credential }}</code>
        </div>

        <div v-if="copyErrorMsg" class="copy-error-alert" role="alert">
          {{ copyErrorMsg }}
        </div>

        <div class="warning-callout">
          <p class="warning-title">⚠️ 安全提醒</p>
          <p class="warning-desc">
            此服务调用凭据<strong>仅在当前弹窗中展示一次</strong>。关闭此窗口后不再显示，无法重新获取。请立即复制并妥善保管。
          </p>
        </div>
      </div>
      <div class="modal-footer">
        <button
          type="button"
          class="btn btn-secondary"
          @click="handleCopy"
        >
          <span v-if="copyStatus === 'success'">✓ 已复制到剪贴板</span>
          <span v-else-if="copyStatus === 'failed'">复制未成功，点击重试</span>
          <span v-else>复制凭据</span>
        </button>
        <button
          type="button"
          class="btn btn-primary"
          @click="emit('close')"
        >
          我已保存，关闭窗口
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
  z-index: 1100;
  padding: 1rem;
}

.modal-dialog {
  background-color: #ffffff;
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lg);
  width: 100%;
  max-width: 520px;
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

.desc {
  font-size: 0.875rem;
  color: var(--color-text-sub);
  margin-bottom: 0.75rem;
}

.credential-box {
  background-color: #f8fafc;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  padding: 0.875rem 1rem;
  margin-bottom: 0.75rem;
  word-break: break-all;
  user-select: all;
}

.credential-text {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 0.875rem;
  color: var(--color-primary);
  font-weight: 600;
}

.copy-error-alert {
  font-size: 0.8125rem;
  color: var(--color-danger);
  background-color: var(--color-danger-bg);
  padding: 0.5rem 0.75rem;
  border-radius: var(--radius-sm);
  margin-bottom: 0.75rem;
}

.warning-callout {
  background-color: var(--color-warning-bg);
  border: 1px solid #fed7aa;
  border-radius: var(--radius-md);
  padding: 0.75rem 1rem;
}

.warning-title {
  font-size: 0.8125rem;
  font-weight: 600;
  color: #9a3412;
  margin-bottom: 0.25rem;
}

.warning-desc {
  font-size: 0.75rem;
  color: #c2410c;
  line-height: 1.4;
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
