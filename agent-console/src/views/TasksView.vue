<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { listTasks, cancelTask } from '@/api/tasks'
import type { TaskRecord, TaskStatus } from '@/types/task'
import { isTaskTerminal } from '@/types/task'
import StatusBadge from '@/components/common/StatusBadge.vue'
import ConfirmDialog from '@/components/common/ConfirmDialog.vue'
import EmptyState from '@/components/common/EmptyState.vue'
import ErrorAlert from '@/components/common/ErrorAlert.vue'
import LoadingState from '@/components/common/LoadingState.vue'

const loading = ref(false)
const refreshing = ref(false)
const tasks = ref<TaskRecord[]>([])
const viewError = ref<unknown>(null)
const statusFilter = ref<string>('all')

// Cancel Task Confirm State
const cancelDialogOpen = ref(false)
const targetTask = ref<TaskRecord | null>(null)
const cancelLoading = ref(false)
const cancelError = ref<unknown>(null)

async function loadTasks(isManualRefresh = false) {
  if (isManualRefresh) {
    refreshing.value = true
  } else {
    loading.value = true
  }
  viewError.value = null

  try {
    const list = await listTasks()
    tasks.value = list
  } catch (err) {
    viewError.value = err
  } finally {
    loading.value = false
    refreshing.value = false
  }
}

onMounted(() => {
  loadTasks()
})

const filteredTasks = computed(() => {
  if (statusFilter.value === 'all') return tasks.value
  if (statusFilter.value === 'active') {
    return tasks.value.filter((t) => !isTaskTerminal(t.status))
  }
  if (statusFilter.value === 'terminal') {
    return tasks.value.filter((t) => isTaskTerminal(t.status))
  }
  return tasks.value.filter((t) => t.status === statusFilter.value)
})

function promptCancel(task: TaskRecord) {
  if (isTaskTerminal(task.status)) return
  targetTask.value = task
  cancelError.value = null
  cancelDialogOpen.value = true
}

async function handleConfirmCancel() {
  if (!targetTask.value || cancelLoading.value) return
  cancelLoading.value = true
  cancelError.value = null

  try {
    await cancelTask(targetTask.value.id)
    cancelDialogOpen.value = false
    targetTask.value = null
    await loadTasks(true)
  } catch (err) {
    cancelError.value = err
  } finally {
    cancelLoading.value = false
  }
}

function formatDate(isoStr?: string | null): string {
  if (!isoStr) return '-'
  try {
    const d = new Date(isoStr)
    return d.toLocaleString()
  } catch {
    return isoStr
  }
}
</script>

<template>
  <div class="tasks-view">
    <!-- Header -->
    <div class="page-header">
      <div class="breadcrumb">系统管理 / 任务记录</div>
      <div class="header-action-row">
        <div>
          <h1 class="page-title">任务记录</h1>
          <p class="page-subtitle">
            查看公共 Agent 调度与执行生命周期，支持对执行中任务进行安全中断。
          </p>
        </div>
        <button
          type="button"
          class="btn btn-secondary"
          :disabled="loading || refreshing"
          @click="loadTasks(true)"
        >
          <span>{{ refreshing ? '刷新中...' : '↻ 刷新任务' }}</span>
        </button>
      </div>
    </div>

    <ErrorAlert
      v-if="viewError"
      :error="viewError"
      @dismiss="viewError = null"
    />

    <!-- Filter Bar -->
    <div class="filter-bar">
      <div class="filter-group">
        <label class="filter-label" for="task-status-filter">状态筛选：</label>
        <select
          id="task-status-filter"
          v-model="statusFilter"
          class="form-select filter-select"
        >
          <option value="all">全部状态 ({{ tasks.length }})</option>
          <option value="active">运行 / 排队中</option>
          <option value="terminal">已结束 (终态)</option>
          <option value="ready">已完成 (ready)</option>
          <option value="failed">失败 (failed)</option>
          <option value="cancelled">已取消 (cancelled)</option>
          <option value="timed_out">已超时 (timed_out)</option>
          <option value="interrupted">已中断 (interrupted)</option>
        </select>
      </div>

      <div class="security-privacy-hint">
        <span>🔒 隐私安全约定：管理控制台仅脱敏展示调度状态与时间，不展示任何业务表内容、用户提示词或生成提案。</span>
      </div>
    </div>

    <LoadingState v-if="loading" text="正在加载任务调度记录..." />

    <!-- Table Card -->
    <div v-else-if="tasks.length > 0" class="card table-card">
      <div class="table-container">
        <table class="data-table">
          <thead>
            <tr>
              <th>任务 ID</th>
              <th>接入系统 (Client)</th>
              <th>租户 / 操作者</th>
              <th>Agent 能力</th>
              <th>当前状态</th>
              <th>创建 / 更新时间</th>
              <th>错误信息</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="task in filteredTasks" :key="task.id">
              <td>
                <span class="task-id">{{ task.id }}</span>
              </td>
              <td>
                <span class="client-id">{{ task.clientId }}</span>
              </td>
              <td>
                <div class="scope-col">
                  <span class="tenant-tag">{{ task.tenantId }}</span>
                  <span class="actor-sub">{{ task.actorId }}</span>
                </div>
              </td>
              <td>
                <span class="agent-tag">{{ task.agentId }}</span>
              </td>
              <td>
                <StatusBadge :status="task.status" type="task" />
              </td>
              <td>
                <div class="time-col">
                  <span>{{ formatDate(task.createdAt) }}</span>
                  <span v-if="task.updatedAt !== task.createdAt" class="time-sub">
                    更新: {{ formatDate(task.updatedAt) }}
                  </span>
                </div>
              </td>
              <td>
                <span v-if="task.errorCode" class="error-code-badge">
                  {{ task.errorCode }}
                </span>
                <span v-else class="dash-muted">-</span>
              </td>
              <td style="text-align: right">
                <button
                  type="button"
                  :class="['btn', 'btn-link', 'danger', { disabled: isTaskTerminal(task.status) }]"
                  :disabled="isTaskTerminal(task.status)"
                  :title="isTaskTerminal(task.status) ? '任务已处于终态，不可取消' : '取消此任务'"
                  @click="promptCancel(task)"
                >
                  取消任务
                </button>
              </td>
            </tr>

            <tr v-if="filteredTasks.length === 0">
              <td colspan="8" style="text-align: center; color: var(--color-text-muted); padding: 2rem;">
                未找到匹配筛选条件的任务记录
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="table-footer">
        <span>共 {{ tasks.length }} 条调度任务记录（当前显示 {{ filteredTasks.length }} 条）</span>
      </div>
    </div>

    <!-- Empty State -->
    <EmptyState
      v-else
      title="暂无任务记录"
      description="当业务接入系统发起 SQL Agent 接口生成或解析请求时，调度与执行状态将在此处实时展示。"
    />

    <!-- Cancel Confirmation Dialog -->
    <ConfirmDialog
      :open="cancelDialogOpen"
      title="确认取消任务"
      :message="`确定要取消任务「${targetTask?.id}」吗？\n取消将中断服务器对该任务的后续生成与校验。`"
      confirm-text="确认取消任务"
      danger
      :loading="cancelLoading"
      :error="cancelError"
      @confirm="handleConfirmCancel"
      @cancel="cancelDialogOpen = false"
      @clear-error="cancelError = null"
    />
  </div>
</template>

<style scoped>
.tasks-view {
  padding: 1.5rem 2rem;
  max-width: 1200px;
  margin: 0 auto;
}

@media (max-width: 480px) {
  .tasks-view {
    padding: 1rem 0.75rem;
  }
}

.page-header {
  margin-bottom: 1.5rem;
}

.breadcrumb {
  font-size: 0.75rem;
  color: var(--color-text-muted);
  margin-bottom: 0.375rem;
}

.header-action-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-end;
  gap: 1rem;
}

.page-title {
  font-size: 1.375rem;
  font-weight: 700;
  color: var(--color-text-main);
  letter-spacing: -0.01em;
}

.page-subtitle {
  font-size: 0.875rem;
  color: var(--color-text-sub);
  margin-top: 0.25rem;
}

.filter-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 1rem;
  margin-bottom: 1.25rem;
  flex-wrap: wrap;
}

.filter-group {
  display: flex;
  align-items: center;
  gap: 0.5rem;
}

.filter-label {
  font-size: 0.8125rem;
  color: var(--color-text-sub);
  white-space: nowrap;
}

.filter-select {
  width: auto;
  min-width: 160px;
}

.security-privacy-hint {
  font-size: 0.75rem;
  color: var(--color-text-muted);
}

.table-card {
  padding: 0;
  margin-bottom: 1.5rem;
}

.task-id {
  font-family: monospace;
  font-size: 0.8125rem;
  font-weight: 600;
  color: var(--color-primary);
}

.client-id {
  font-family: monospace;
  font-size: 0.75rem;
  color: var(--color-text-sub);
}

.scope-col {
  display: flex;
  flex-direction: column;
  gap: 0.15rem;
}

.tenant-tag {
  font-family: monospace;
  font-size: 0.75rem;
  background-color: #f1f5f9;
  padding: 0.1rem 0.35rem;
  border-radius: 3px;
  width: fit-content;
}

.actor-sub {
  font-size: 0.6875rem;
  color: var(--color-text-muted);
}

.agent-tag {
  font-size: 0.75rem;
  color: #1e40af;
  background-color: #eff6ff;
  padding: 0.1rem 0.4rem;
  border-radius: 4px;
  font-family: monospace;
}

.time-col {
  display: flex;
  flex-direction: column;
  font-size: 0.75rem;
  color: var(--color-text-main);
}

.time-sub {
  font-size: 0.6875rem;
  color: var(--color-text-muted);
}

.error-code-badge {
  font-size: 0.6875rem;
  background-color: var(--color-danger-bg);
  color: var(--color-danger);
  padding: 0.1rem 0.35rem;
  border-radius: 3px;
  font-family: monospace;
}

.dash-muted {
  color: var(--color-text-muted);
}

.btn-link.danger {
  color: var(--color-danger);
}

.btn-link.danger:hover:not(:disabled) {
  color: #b91c1c;
}

.btn-link.disabled {
  opacity: 0.35;
  cursor: not-allowed;
  text-decoration: none;
}

.table-footer {
  padding: 0.75rem 1rem;
  font-size: 0.75rem;
  color: var(--color-text-muted);
  border-top: 1px solid var(--color-border);
  background-color: #f8fafc;
  border-radius: 0 0 var(--radius-lg) var(--radius-lg);
}
</style>
