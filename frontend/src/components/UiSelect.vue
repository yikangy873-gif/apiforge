<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ChevronDown, Check, Search, X } from 'lucide-vue-next'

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
  searchable?: boolean
  keyword?: string
  searchPlaceholder?: string
  ariaLabel?: string
}>(), {
  id: '',
  modelValue: null,
  placeholder: '请选择',
  disabled: false,
  size: 'md',
  align: 'left',
  showTriggerBadge: true,
  searchable: false,
  keyword: '',
  searchPlaceholder: '',
  ariaLabel: '',
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: any): void
  (e: 'change', value: any): void
  (e: 'update:keyword', value: string): void
  (e: 'keyword-confirm', value: string): void
}>()

const open = ref(false)
const dropUp = ref(false)
const resolvedAlign = ref<'left' | 'right'>(props.align)
const selectRef = ref<HTMLElement | null>(null)
const inputRef = ref<HTMLInputElement | null>(null)
const isFocused = ref(false)
const typingQuery = ref<string | null>(null)

const selectedOption = computed(() => {
  return props.options.find(o => o.value === props.modelValue)
})

const hasActiveValue = computed(() => {
  const hasModel = props.modelValue !== null && props.modelValue !== undefined && props.modelValue !== ''
  const hasKw = Boolean((props.keyword || '').trim())
  const hasTyping = Boolean((typingQuery.value || '').trim())
  return hasModel || hasKw || hasTyping
})

const displayInputValue = computed(() => {
  if (typingQuery.value !== null) {
    return typingQuery.value
  }
  if (props.keyword) {
    return props.keyword
  }
  if (isFocused.value) {
    return ''
  }
  if (props.modelValue !== null && props.modelValue !== undefined && props.modelValue !== '') {
    return selectedOption.value?.label || String(props.modelValue)
  }
  return ''
})

const effectivePlaceholder = computed(() => {
  if (isFocused.value && props.modelValue && selectedOption.value) {
    return `${selectedOption.value.label}（输入关键字模糊匹配）`
  }
  return props.searchPlaceholder || selectedOption.value?.label || props.placeholder
})

const activeFilterKeyword = computed(() => {
  const raw = typingQuery.value !== null ? typingQuery.value : (props.keyword || '')
  return raw.trim()
})

const filteredOptions = computed(() => {
  if (!props.searchable || !activeFilterKeyword.value) {
    return props.options
  }
  const q = activeFilterKeyword.value.toLowerCase()
  return props.options.filter((opt) => {
    if (opt.value === '' || opt.value === null) return false
    const labelMatch = (opt.label || '').toLowerCase().includes(q)
    const descMatch = (opt.desc || '').toLowerCase().includes(q)
    const badgeMatch = (opt.badge || '').toLowerCase().includes(q)
    const valMatch = String(opt.value ?? '').toLowerCase().includes(q)
    return labelMatch || descMatch || badgeMatch || valMatch
  })
})

function updateDropdownPosition() {
  if (!selectRef.value) return
  const rect = selectRef.value.getBoundingClientRect()
  const spaceBelow = window.innerHeight - rect.bottom
  dropUp.value = spaceBelow < 240 && rect.top > spaceBelow

  const container = selectRef.value.closest('main, .modal-dialog, .detail-drawer')
  const containerRect = container ? container.getBoundingClientRect() : null
  const boundsLeft = containerRect ? containerRect.left : 0
  const boundsRight = containerRect ? containerRect.right : window.innerWidth
  const spaceRight = boundsRight - rect.left
  const spaceLeft = rect.right - boundsLeft

  if (props.align === 'right' && spaceLeft < 320 && spaceRight > spaceLeft) {
    resolvedAlign.value = 'left'
  } else if (props.align === 'left' && spaceRight < 260 && spaceLeft > spaceRight) {
    resolvedAlign.value = 'right'
  } else {
    resolvedAlign.value = props.align
  }
}

function openMenu() {
  if (props.disabled) return
  if (!open.value) {
    updateDropdownPosition()
    open.value = true
  }
}

function toggle() {
  if (props.disabled) return
  if (!open.value) {
    updateDropdownPosition()
    open.value = true
    if (props.searchable) {
      inputRef.value?.focus()
    }
  } else {
    open.value = false
  }
}

function onSearchableTriggerClick() {
  if (props.disabled) return
  openMenu()
  inputRef.value?.focus()
}

function onInputFocus() {
  isFocused.value = true
  typingQuery.value = props.keyword ? props.keyword : null
  openMenu()
}

function onInputBlur() {
  isFocused.value = false
}

function onSearchInput(e: Event) {
  const target = e.target as HTMLInputElement
  const val = target.value
  typingQuery.value = val
  openMenu()
  if (props.modelValue !== '' && props.modelValue !== null && props.modelValue !== undefined) {
    emit('update:modelValue', '')
  }
  emit('update:keyword', val)
}

function confirmFuzzyKeyword() {
  if (!props.searchable) return
  const kw = (typingQuery.value !== null ? typingQuery.value : (props.keyword || '')).trim()
  typingQuery.value = null
  open.value = false
  if (props.modelValue !== '' && props.modelValue !== null && props.modelValue !== undefined) {
    emit('update:modelValue', '')
  }
  emit('update:keyword', kw)
  emit('keyword-confirm', kw)
  inputRef.value?.blur()
}

function clearSelection() {
  if (props.disabled) return
  const hadModel = props.modelValue !== '' && props.modelValue !== null && props.modelValue !== undefined
  const hadKw = Boolean((props.keyword || '').trim() || (typingQuery.value || '').trim())
  typingQuery.value = null
  open.value = false
  emit('update:keyword', '')
  if (hadModel) {
    emit('update:modelValue', '')
    emit('change', '')
  } else if (hadKw) {
    emit('keyword-confirm', '')
  }
}

function selectItem(opt: SelectOption) {
  if (opt.disabled) return
  typingQuery.value = null
  if (props.searchable && props.keyword) {
    emit('update:keyword', '')
  }
  emit('update:modelValue', opt.value)
  emit('change', opt.value)
  open.value = false
}

function onNativeChange(e: Event) {
  const target = e.target as HTMLSelectElement
  const val = target.value
  const found = props.options.find(o => String(o.value ?? '') === val)
  const resolvedValue = found ? found.value : val
  if (props.searchable && props.keyword) {
    emit('update:keyword', '')
  }
  emit('update:modelValue', resolvedValue)
  emit('change', resolvedValue)
}

function onClickOutside(e: MouseEvent) {
  if (selectRef.value && !selectRef.value.contains(e.target as Node)) {
    if (props.searchable && typingQuery.value !== null) {
      const kw = typingQuery.value.trim()
      typingQuery.value = null
      emit('update:keyword', kw)
      emit('keyword-confirm', kw)
    }
    open.value = false
  }
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape' && open.value) {
    typingQuery.value = null
    open.value = false
    inputRef.value?.blur()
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
    :class="[`size-${size}`, `align-${resolvedAlign}`, { 'is-open': open, 'is-disabled': disabled, 'drop-up': dropUp, 'is-searchable': searchable }]"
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

    <!-- Searchable Combobox Trigger -->
    <div
      v-if="searchable"
      class="ui-select-trigger is-searchable-trigger"
      :class="{ 'is-disabled': disabled }"
      @click="onSearchableTriggerClick"
    >
      <div class="trigger-content searchable-content">
        <slot name="prefix" />
        <span
          v-if="!isFocused && !keyword && showTriggerBadge && selectedOption?.badge"
          :class="['method-badge', selectedOption.badge.toLowerCase()]"
        >
          {{ selectedOption.badge }}
        </span>
        <span
          v-else-if="keyword && !modelValue"
          class="fuzzy-mode-badge"
        >
          模糊
        </span>
        <input
          ref="inputRef"
          type="text"
          class="ui-select-search-input"
          :value="displayInputValue"
          :placeholder="effectivePlaceholder"
          :aria-label="ariaLabel || placeholder"
          :disabled="disabled"
          @focus="onInputFocus"
          @blur="onInputBlur"
          @input="onSearchInput"
          @keydown.enter.prevent="confirmFuzzyKeyword"
        />
      </div>
      <div class="trigger-right-actions">
        <button
          v-if="hasActiveValue && !disabled"
          type="button"
          class="trigger-clear-btn"
          title="清空"
          @mousedown.prevent.stop="clearSelection"
        >
          <X :size="12" />
        </button>
        <ChevronDown
          :size="13"
          class="trigger-chevron"
          @mousedown.prevent.stop="toggle"
        />
      </div>
    </div>

    <!-- Standard Button Trigger -->
    <button
      v-else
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
        <!-- Fuzzy Match Option when user types keyword -->
        <div
          v-if="searchable && activeFilterKeyword"
          class="ui-select-option fuzzy-match-option"
          :class="{ 'is-selected': !modelValue && keyword === activeFilterKeyword }"
          role="option"
          @mousedown.prevent="confirmFuzzyKeyword"
        >
          <div class="opt-left">
            <Search :size="13" class="fuzzy-opt-icon" />
            <span class="opt-label">模糊匹配「{{ activeFilterKeyword }}」</span>
            <span class="opt-desc">按关键字检索</span>
          </div>
          <div class="opt-check-wrap">
            <Check v-if="!modelValue && keyword === activeFilterKeyword" :size="13" class="opt-check" />
          </div>
        </div>

        <div
          v-for="opt in filteredOptions"
          :key="String(opt.value)"
          :class="[
            'ui-select-option',
            {
              'is-selected': !keyword && opt.value === modelValue,
              'is-disabled': opt.disabled
            }
          ]"
          role="option"
          :aria-selected="!keyword && opt.value === modelValue"
          :title="opt.desc ? `${opt.label} (${opt.desc})` : opt.label"
          @mousedown.prevent="selectItem(opt)"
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
            <Check v-if="!keyword && opt.value === modelValue" :size="13" class="opt-check" />
          </div>
        </div>

        <div
          v-if="searchable && !filteredOptions.length && !activeFilterKeyword"
          class="ui-select-empty"
        >
          暂无可选项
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

.ui-select.is-open .ui-select-trigger,
.ui-select .ui-select-trigger.is-searchable-trigger:focus-within {
  border-color: #0052d9;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.12);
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

.searchable-content {
  flex: 1;
  height: 100%;
}

.ui-select .ui-select-trigger input.ui-select-search-input,
.ui-select .ui-select-trigger input.ui-select-search-input:hover,
.ui-select .ui-select-trigger input.ui-select-search-input:focus {
  width: 100% !important;
  height: 100% !important;
  min-width: 0 !important;
  border: 0 !important;
  border-radius: 0 !important;
  outline: none !important;
  box-shadow: none !important;
  background: transparent !important;
  font-size: inherit;
  font-family: inherit;
  color: #1e293b;
  padding: 0 !important;
  margin: 0 !important;
  line-height: 1.4;
  text-overflow: ellipsis;
}

.ui-select .ui-select-trigger input.ui-select-search-input::placeholder {
  color: #64748b;
  font-weight: 400;
}

.ui-select.is-open .ui-select-trigger input.ui-select-search-input::placeholder,
.ui-select .ui-select-trigger.is-searchable-trigger:focus-within input.ui-select-search-input::placeholder {
  color: #94a3b8;
}

.fuzzy-mode-badge {
  font-size: 10px;
  font-weight: 600;
  padding: 1px 5px;
  border-radius: 3px;
  background: #eff6ff;
  color: #0052d9;
  border: 1px solid #bfdbfe;
  flex-shrink: 0;
}

.trigger-right-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.trigger-clear-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  padding: 0;
  border: none;
  border-radius: 50%;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  transition: all 0.12s ease;
}

.trigger-clear-btn:hover {
  background: #e2e8f0;
  color: #334155;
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
  max-width: min(380px, calc(100vw - 240px));
  max-height: 280px;
  overflow-y: auto;
  overflow-x: hidden;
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

.fuzzy-match-option {
  border-bottom: 1px dashed #e2e8f0;
  margin-bottom: 2px;
  color: #0052d9;
  background: #f8fafc;
}

.fuzzy-match-option:hover {
  background: #eff6ff;
  color: #0052d9;
}

.fuzzy-opt-icon {
  color: #0052d9;
  flex-shrink: 0;
}

.ui-select-empty {
  padding: 10px 12px;
  font-size: 12px;
  color: #94a3b8;
  text-align: center;
}

.opt-left {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  flex: 1;
  overflow: hidden;
}

.opt-label {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.opt-desc {
  font-size: 11px;
  color: #94a3b8;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 180px;
  flex-shrink: 0;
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
