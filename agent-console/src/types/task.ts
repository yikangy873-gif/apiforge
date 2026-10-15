export type TaskStatus =
  | 'queued'
  | 'preparing_context'
  | 'understanding'
  | 'needs_clarification'
  | 'generating'
  | 'validating'
  | 'ready'
  | 'failed'
  | 'cancelled'
  | 'timed_out'
  | 'interrupted'

export const TERMINAL_TASK_STATUSES: TaskStatus[] = [
  'ready',
  'failed',
  'cancelled',
  'timed_out',
  'interrupted'
]

export function isTaskTerminal(status: TaskStatus | string): boolean {
  return TERMINAL_TASK_STATUSES.includes(status as TaskStatus)
}

export interface TaskRecord {
  id: string
  clientId: string
  tenantId: string
  actorId: string
  agentId: string
  status: TaskStatus
  createdAt: string
  updatedAt: string
  errorCode?: string | null
}
