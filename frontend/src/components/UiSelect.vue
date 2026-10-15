<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ChevronDown, Check } from 'lucide-vue-next'

export interface SelectOption {
  label: string
  value: string | number | null
  badge?: string
  desc?: string
  disabled?: boolean
}

const props = withDefaults(defineProps<{
  id?: string
  modelValue?: string | number | null
  options: SelectOption[] | Array<{ label: string; value: string | number | null; badge?: string; desc?: string; disabled?: boolean }>
  placeholder?: string
  disabled?: boolean
  size?: 'xs' | 'sm' | 'md'
  align?: 'left' | 'right'
  showTriggerBadge?: boolean
}>(), {
  id: '',
  modelValue: null,
  placeholder: '请选择',
  disabled: false,
  size: 'md',
  align: 'right',
  showTriggerBadge: true
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: any): void
  (e: 'change', value: any): void
}>()

const open = ref(false)
const dropUp = ref(false)
const selectRef = ref<HTMLElement | null>(null)

const selectedOption = computed(() => {
  return props.options.find(o => o.value === props.modelValue)
})

function toggle() {
  if (props.disabled) return
  if (!open.value && selectRef.value) {
    const rect = selectRef.value.getBoundingClientRect()
    const spaceBelow = window.innerHeight - rect.bottom
    dropUp.value = spaceBelow < 240 && rect.top > spaceBelow
  }
  open.value = !open.value
}

function selectItem(opt: SelectOption) {
  if (opt.disabled) return
  emit('update:modelValue', opt.value)
  emit('change', opt.value)
  open.value = false
}

function onNativeChange(e: Event) {
  const target = e.target as HTMLSelectElement
  const val = target.value
  const found = props.options.find(o => String(o.value ?? '') === val)
  const resolvedValue = found ? found.value : val
  emit('update:modelValue', resolvedValue)
  emit('change', resolvedValue)
}

function onClickOutside(e: MouseEvent) {
  if (selectRef.value && !selectRef.value.contains(e.target as Node)) {
    open.value = false
  }
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape' && open.value) {
    open.value = false
  }
}

onMounted(() => {
  window.addEventListener('click', onClickOutside)
  window.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  window.removeEventListener('click', onClickOutside)
  window.removeEventListener('keydown', onKeydown)
})
</script>

<template>
  <div
    ref="selectRef"
    class="ui-select"
    :class="[`size-${size}`, `align-${align}`, { 'is-open': open, 'is-disabled': disabled, 'drop-up': dropUp }]"
  >
    <!-- Hidden native select for SSR, form integration, and test accessibility -->
    <select
      :id="id || undefined"
      class="ui-select-native-hidden"
      :value="modelValue ?? ''"
      :disabled="disabled"
      tabindex="-1"
      aria-hidden="true"
      @change="onNativeChange"
    >
      <option
        v-for="opt in options"
        :key="String(opt.value)"
        :value="opt.value ?? ''"
        :disabled="opt.disabled"
      >
        {{ opt.label }}
      </option>
    </select>

    <button
      type="button"
      class="ui-select-trigger"
      :disabled="disabled"
      @click="toggle"
    >
      <div class="trigger-content">
        <slot name="prefix" />
        <span
          v-if="showTriggerBadge && selectedOption?.badge"
          :class="['method-badge', selectedOption.badge.toLowerCase()]"
        >
          {{ selectedOption.badge }}
        </span>
        <slot name="trigger-label" :option="selectedOption">
          <span
            v-if="!showTriggerBadge || !selectedOption?.badge || selectedOption.badge.toUpperCase() !== selectedOption.label.toUpperCase()"
            class="trigger-label"
          >
            {{ selectedOption?.label || placeholder }}
          </span>
        </slot>
      </div>
      <ChevronDown :size="13" class="trigger-chevron" />
    </button>

    <transition name="select-fade">
      <div v-if="open" class="ui-select-menu" role="listbox">
        <div
          v-for="opt in options"
          :key="String(opt.value)"
          :class="[
            'ui-select-option',
            {
              'is-selected': opt.value === modelValue,
              'is-disabled': opt.disabled
            }
          ]"
          role="option"
          :aria-selected="opt.value === modelValue"
          :title="opt.label"
          @click="selectItem(opt)"
        >
          <slot name="option" :option="opt">
            <div class="opt-left">
              <span v-if="opt.badge" :class="['method-badge', opt.badge.toLowerCase()]">
                {{ opt.badge }}
              </span>
              <span v-if="!opt.badge || opt.badge.toUpperCase() !== opt.label.toUpperCase()" class="opt-label">{{ opt.label }}</span>
              <span v-if="opt.desc" class="opt-desc">{{ opt.desc }}</span>
            </div>
          </slot>

          <div class="opt-check-wrap">
            <Check v-if="opt.value === modelValue" :size="13" class="opt-check" />
          </div>
        </div>
      </div>
    </transition>
  </div>
</template>

<style scoped>
.ui-select {
  position: relative;
  display: inline-block;
  user-select: none;
  font-family: inherit;
}

.ui-select.is-open {
  z-index: 60;
}

.ui-select-native-hidden {
  position: absolute !important;
  width: 1px !important;
  height: 1px !important;
  padding: 0 !important;
  margin: -1px !important;
  overflow: hidden !important;
  clip: rect(0, 0, 0, 0) !important;
  white-space: nowrap !important;
  border: 0 !important;
  opacity: 0 !important;
  pointer-events: none !important;
}

.ui-select-trigger {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  background: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  color: #1e293b;
  cursor: pointer;
  outline: none;
  transition: all 0.15s ease;
  white-space: nowrap;
}

.ui-select.size-xs .ui-select-trigger {
  height: 24px;
  padding: 0 6px;
  font-size: 11px;
}

.ui-select.size-sm .ui-select-trigger {
  height: 28px;
  padding: 0 8px;
  font-size: 12px;
}

.ui-select.size-md .ui-select-trigger {
  height: 32px;
  padding: 0 10px;
  font-size: 12.5px;
}

.ui-select-trigger:hover:not(:disabled) {
  border-color: #94a3b8;
  background: #fcfdfe;
}

.ui-select.is-open .ui-select-trigger {
  border-color: #0052d9;
  box-shadow: 0 0 0 3px rgba(0, 82, 217, 0.1);
  background: #ffffff;
}

.ui-select.is-disabled .ui-select-trigger {
  opacity: 0.55;
  cursor: not-allowed;
  background: #f8fafc;
}

.trigger-content {
  display: flex;
  align-items: center;
  gap: 6px;
  overflow: hidden;
  text-overflow: ellipsis;
  min-width: 0;
}

.trigger-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trigger-chevron {
  color: #94a3b8;
  transition: transform 0.2s ease, color 0.15s ease;
  flex-shrink: 0;
}

.ui-select.is-open .trigger-chevron {
  transform: rotate(180deg);
  color: #0052d9;
}

/* Dropdown Menu */
.ui-select-menu {
  position: absolute;
  top: calc(100% + 4px);
  min-width: 100%;
  width: max-content;
  max-width: 420px;
  max-height: 280px;
  overflow-y: auto;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  box-shadow: 0 10px 25px -5px rgba(15, 23, 42, 0.14), 0 8px 10px -6px rgba(15, 23, 42, 0.08);
  padding: 4px;
  z-index: 100;
}

.ui-select.drop-up .ui-select-menu {
  top: auto;
  bottom: calc(100% + 4px);
  box-shadow: 0 -10px 25px -5px rgba(15, 23, 42, 0.14), 0 -8px 10px -6px rgba(15, 23, 42, 0.08);
}

.ui-select.align-right .ui-select-menu {
  right: 0;
  left: auto;
}

.ui-select.align-left .ui-select-menu {
  left: 0;
  right: auto;
}

.ui-select-option {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 6px 10px;
  border-radius: 5px;
  font-size: 12.5px;
  color: #334155;
  cursor: pointer;
  transition: all 0.12s ease;
}

.ui-select-option:hover:not(.is-disabled) {
  background: #f1f5f9;
  color: #0f172a;
}

.ui-select-option.is-selected {
  background: #eff6ff;
  color: #0052d9;
  font-weight: 550;
}

.ui-select-option.is-disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.opt-left {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.opt-label {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.opt-desc {
  font-size: 11px;
  color: #94a3b8;
}

.opt-check-wrap {
  width: 14px;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.opt-check {
  color: #0052d9;
}

/* Badges */
.method-badge {
  font-size: 9.5px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 3px;
  text-transform: uppercase;
  flex-shrink: 0;
  letter-spacing: 0.02em;
}

.method-badge.get {
  background: #e0f2fe;
  color: #0369a1;
}

.method-badge.post {
  background: #eff6ff;
  color: #0052d9;
}

.method-badge.put {
  background: #fef3c7;
  color: #b45309;
}

.method-badge.delete {
  background: #fee2e2;
  color: #b91c1c;
}

.method-badge.pg,
.method-badge.postgresql {
  background: #ecfdf5;
  color: #059669;
}

/* Data Type Badges */
.method-badge.string,
.method-badge.str {
  background: #eff6ff;
  color: #1d4ed8;
  border: 1px solid #dbeafe;
}

.method-badge.integer,
.method-badge.int {
  background: #ecfdf5;
  color: #047857;
  border: 1px solid #d1fae5;
}

.method-badge.number,
.method-badge.num {
  background: #f0fdf4;
  color: #15803d;
  border: 1px solid #dcfce7;
}

.method-badge.boolean,
.method-badge.bool {
  background: #fdf4ff;
  color: #9333ea;
  border: 1px solid #f5d0fe;
}

.method-badge.array,
.method-badge.arr {
  background: #eef2ff;
  color: #4f46e5;
  border: 1px solid #e0e7ff;
}

.method-badge.json {
  background: #fff7ed;
  color: #c2410c;
  border: 1px solid #ffedd5;
}

.method-badge.jsonb {
  background: #fef3c7;
  color: #b45309;
  border: 1px solid #fde68a;
}

/* Transitions */
.select-fade-enter-active,
.select-fade-leave-active {
  transition: opacity 0.15s ease, transform 0.15s ease;
}

.select-fade-enter-from,
.select-fade-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}
</style>
