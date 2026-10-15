import { ref, onMounted, onUnmounted, watch, type Ref } from 'vue'

interface ModalStackEntry {
  id: string
  onEscape?: () => void
  isBusy: () => boolean
}

const modalStack: ModalStackEntry[] = []

// Global keydown listener for ESC key that only closes the topmost modal
if (typeof window !== 'undefined') {
  window.addEventListener('keydown', (e: KeyboardEvent) => {
    if (e.key === 'Escape' && modalStack.length > 0) {
      const top = modalStack[modalStack.length - 1]
      if (top.onEscape && !top.isBusy()) {
        e.preventDefault()
        e.stopPropagation()
        top.onEscape()
      }
    }
  }, true) // Capture phase to prevent bubbling
}

const FOCUSABLE_SELECTOR =
  'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'

export function useDialogFocus(options: {
  open: Ref<boolean>
  dialogRef: Ref<HTMLElement | null>
  isBusy?: Ref<boolean> | (() => boolean)
  onEscape?: () => void
  initialFocusSelector?: string
}) {
  const { open, dialogRef, isBusy, onEscape, initialFocusSelector } = options
  const id = `dialog-${Math.random().toString(36).slice(2, 9)}`
  let previousActiveElement: HTMLElement | null = null
  let boundElement: HTMLElement | null = null
  let focusTimer: ReturnType<typeof setTimeout> | null = null

  function getIsBusy(): boolean {
    if (typeof isBusy === 'function') return isBusy()
    return isBusy?.value ?? false
  }

  function handleTabKey(e: KeyboardEvent) {
    if (e.key !== 'Tab') return

    // Only the topmost dialog handles Tab key trapping
    if (modalStack.length > 0 && modalStack[modalStack.length - 1].id !== id) {
      return
    }

    const root = boundElement || dialogRef.value
    if (!root) return

    const focusable = Array.from(
      root.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR)
    ).filter((el) => el.offsetParent !== null || el.offsetWidth > 0 || el.offsetHeight > 0)

    if (focusable.length === 0) {
      e.preventDefault()
      return
    }

    const first = focusable[0]
    const last = focusable[focusable.length - 1]

    if (e.shiftKey) {
      if (document.activeElement === first || !root.contains(document.activeElement)) {
        e.preventDefault()
        last.focus()
      }
    } else {
      if (document.activeElement === last || !root.contains(document.activeElement)) {
        e.preventDefault()
        first.focus()
      }
    }
  }

  function activate() {
    if (typeof document !== 'undefined') {
      previousActiveElement = document.activeElement as HTMLElement | null
    }

    const existingIndex = modalStack.findIndex((m) => m.id === id)
    if (existingIndex === -1) {
      modalStack.push({
        id,
        onEscape,
        isBusy: getIsBusy
      })
    }

    if (focusTimer !== null) {
      clearTimeout(focusTimer)
      focusTimer = null
    }

    const targetEl = dialogRef.value
    if (targetEl && targetEl !== boundElement) {
      if (boundElement) {
        boundElement.removeEventListener('keydown', handleTabKey)
      }
      boundElement = targetEl
      boundElement.addEventListener('keydown', handleTabKey)
    }

    // Next tick focus
    focusTimer = setTimeout(() => {
      const el = boundElement || dialogRef.value
      if (!el) return

      if (!boundElement && dialogRef.value) {
        boundElement = dialogRef.value
        boundElement.addEventListener('keydown', handleTabKey)
      }

      let target: HTMLElement | null = null
      if (initialFocusSelector) {
        target = el.querySelector<HTMLElement>(initialFocusSelector)
      }
      if (!target) {
        target = el.querySelector<HTMLElement>(FOCUSABLE_SELECTOR)
      }

      if (target) {
        target.focus()
      } else {
        el.setAttribute('tabindex', '-1')
        el.focus()
      }
    }, 20)
  }

  function deactivate() {
    if (focusTimer !== null) {
      clearTimeout(focusTimer)
      focusTimer = null
    }

    // Remove from stack
    const index = modalStack.findIndex((m) => m.id === id)
    if (index !== -1) {
      modalStack.splice(index, 1)
    }

    if (boundElement) {
      boundElement.removeEventListener('keydown', handleTabKey)
      boundElement = null
    } else if (dialogRef.value) {
      dialogRef.value.removeEventListener('keydown', handleTabKey)
    }

    // Restore focus
    if (previousActiveElement && typeof previousActiveElement.focus === 'function') {
      try {
        previousActiveElement.focus()
      } catch {
        // ignore if element no longer exists
      }
    }
    previousActiveElement = null
  }

  watch(
    open,
    (isOpen) => {
      if (isOpen) {
        activate()
      } else {
        deactivate()
      }
    },
    { flush: 'post' }
  )

  onMounted(() => {
    if (open.value) {
      activate()
    }
  })

  onUnmounted(() => {
    deactivate()
  })

  return {
    handleTabKey
  }
}
