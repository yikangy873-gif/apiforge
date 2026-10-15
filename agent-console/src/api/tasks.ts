import { request } from './client'
import type { TaskRecord } from '@/types/task'

export async function listTasks(): Promise<TaskRecord[]> {
  return request<TaskRecord[]>('/admin/v1/tasks')
}

export async function cancelTask(id: string): Promise<void> {
  return request<void>(`/admin/v1/tasks/${encodeURIComponent(id)}/cancel`, {
    method: 'POST'
  })
}

export async function getLiveHealth(): Promise<{ status: string }> {
  return request<{ status: string }>('/health/live')
}
