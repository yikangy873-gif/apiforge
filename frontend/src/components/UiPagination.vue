<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ChevronLeft, ChevronRight } from 'lucide-vue-next'

const props = withDefaults(
  defineProps<{
    total: number
    page?: number
    pageSize?: number
    pageSizeOptions?: number[]
    disabled?: boolean
  }>(),
  {
    page: 1,
    pageSize: 10,
    pageSizeOptions: () => [10, 20, 50],
    disabled: false,
  }
)

const emit = defineEmits<{
  (e: 'update:page', page: number): void
  (e: 'update:pageSize', pageSize: number): void
}>()

const totalPages = computed(() => {
  const size = Math.max(1, props.pageSize)
  return Math.max(1, Math.ceil(props.total / size))
})

const jumpInput = ref('')

watch(
  () => props.page,
  () => {
    jumpInput.value = ''
  }
)

function onPageSizeChange(e: Event) {
  const target = e.target as HTMLSelectElement
  const newSize = parseInt(target.value, 10)
  if (!Number.isNaN(newSize) && newSize > 0) {
    emit('update:pageSize', newSize)
    emit('update:page', 1)
  }
}

function goToPage(targetPage: number) {
  if (props.disabled) return
  if (targetPage >= 1 && targetPage <= totalPages.value && targetPage !== props.page) {
    emit('update:page', targetPage)
  }
}

function onJump() {
  const num = parseInt(jumpInput.value.trim(), 10)
  if (!Number.isNaN(num) && num >= 1 && num <= totalPages.value) {
    goToPage(num)
  }
  jumpInput.value = ''
}

const visiblePages = computed(() => {
  const count = totalPages.value
  const current = props.page
  if (count <= 7) {
    return Array.from({ length: count }, (_, i) => i + 1)
  }
  const pages: (number | 'ellipsis-prev' | 'ellipsis-next')[] = [1]
  if (current > 3) {
    pages.push('ellipsis-prev')
  }
  const start = Math.max(2, current - 1)
  const end = Math.min(count - 1, current + 1)
  for (let i = start; i <= end; i++) {
    pages.push(i)
  }
  if (current < count - 2) {
    pages.push('ellipsis-next')
  }
  pages.push(count)
  return pages
})
</script>

<template>
  <footer class="table-pagination-bar" role="navigation" aria-label="分页导航">
    <div class="pagination-info">
      <span class="total-badge">共 <strong class="num">{{ total }}</strong> 条记录</span>
      <div class="page-size-selector">
        <select
          :value="pageSize"
          class="page-size-select"
          :disabled="disabled"
          aria-label="每页显示条数"
          @change="onPageSizeChange"
        >
          <option v-for="opt in pageSizeOptions" :key="opt" :value="opt">
            {{ opt }} 条 / 页
          </option>
        </select>
      </div>
      <span v-if="totalPages > 1" class="page-range">第 {{ page }} / {{ totalPages }} 页</span>
    </div>

    <div class="pagination-controls">
      <button
        type="button"
        class="pagination-nav-btn prev"
        :disabled="page <= 1 || disabled"
        title="上一页"
        aria-label="上一页"
        @click="goToPage(page - 1)"
      >
        <ChevronLeft :size="13" />
        <span>上一页</span>
      </button>

      <div class="page-numbers">
        <template v-for="(p, idx) in visiblePages" :key="idx">
          <span v-if="typeof p === 'string'" class="page-ellipsis">…</span>
          <button
            v-else
            type="button"
            class="page-num-btn"
            :class="{ active: p === page }"
            :disabled="disabled"
            :aria-current="p === page ? 'page' : undefined"
            @click="goToPage(p)"
          >
            {{ p }}
          </button>
        </template>
      </div>

      <button
        type="button"
        class="pagination-nav-btn next"
        :disabled="page >= totalPages || disabled"
        title="下一页"
        aria-label="下一页"
        @click="goToPage(page + 1)"
      >
        <span>下一页</span>
        <ChevronRight :size="13" />
      </button>

      <div v-if="totalPages > 1" class="jump-box">
        <span>跳至</span>
        <input
          v-model="jumpInput"
          type="number"
          min="1"
          :max="totalPages"
          class="jump-input"
          :disabled="disabled"
          aria-label="跳转页码"
          @keydown.enter.prevent="onJump"
        />
        <span>页</span>
      </div>
    </div>
  </footer>
</template>

<style scoped>
.table-pagination-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  background: #fafbfc;
  border-top: 1px solid #e2e8f0;
  font-size: 13px;
  user-select: none;
}

.pagination-info {
  display: flex;
  align-items: center;
  gap: 12px;
  color: #64748b;
}

.total-badge .num {
  color: #0f172a;
  font-weight: 600;
}

.page-size-selector {
  display: inline-flex;
  align-items: center;
}

.page-size-select {
  height: 26px;
  background-color: #f1f5f9;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 500;
  color: #334155;
  padding: 0 22px 0 8px;
  cursor: pointer;
  outline: none;
  transition: all 0.15s ease;
  appearance: none;
  -webkit-appearance: none;
  background-image: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='12' height='12' viewBox='0 0 24 24' fill='none' stroke='%2364748b' stroke-width='2' stroke-linecap='round' stroke-linejoin='round'%3E%3Cpath d='m6 9 6 6 6-6'/%3E%3C/svg%3E");
  background-repeat: no-repeat;
  background-position: right 6px center;
}

.page-size-select:hover:not(:disabled) {
  border-color: #cbd5e1;
  background-color: #ffffff;
}

.page-size-select:focus {
  border-color: #0052d9;
  background-color: #ffffff;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.1);
}

.page-size-select:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.page-range {
  font-size: 12px;
  color: #94a3b8;
}

.pagination-controls {
  display: flex;
  align-items: center;
  gap: 6px;
}

.pagination-nav-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 28px;
  padding: 0 10px;
  font-size: 12px;
  background: #fff;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  color: #334155;
  cursor: pointer;
  transition: all 0.15s ease;
}

.pagination-nav-btn:hover:not(:disabled) {
  background: #f8fafc;
  border-color: #94a3b8;
  color: #0f172a;
}

.pagination-nav-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.page-numbers {
  display: flex;
  align-items: center;
  gap: 4px;
}

.page-num-btn {
  min-width: 28px;
  height: 28px;
  padding: 0 6px;
  font-size: 12px;
  background: #fff;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  color: #334155;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: all 0.15s ease;
}

.page-num-btn:hover:not(:disabled) {
  background: #f8fafc;
  border-color: #94a3b8;
}

.page-num-btn.active {
  background: #0052d9;
  border-color: #0052d9;
  color: #fff;
  font-weight: 600;
}

.page-num-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.page-ellipsis {
  padding: 0 4px;
  color: #94a3b8;
  font-size: 12px;
}

.jump-box {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-left: 8px;
  font-size: 12px;
  color: #64748b;
}

.jump-input {
  width: 44px;
  height: 28px;
  padding: 0 6px;
  font-size: 12px;
  text-align: center;
  border: 1px solid #cbd5e1;
  border-radius: 4px;
  background: #fff;
}

.jump-input:focus {
  outline: none;
  border-color: #0052d9;
  box-shadow: 0 0 0 2px rgba(0, 82, 217, 0.12);
}

@media (max-width: 768px) {
  .table-pagination-bar {
    flex-direction: column;
    gap: 12px;
    align-items: flex-start;
  }
  .pagination-controls {
    width: 100%;
    justify-content: space-between;
    flex-wrap: wrap;
  }
}
</style>
