import { request } from './client'
import type { AgentInfo, AgentSetting, AgentSettingPayload } from '@/types/agent'

export async function listAgents(): Promise<AgentInfo[]> {
  return request<AgentInfo[]>('/admin/v1/agents')
}

export async function getSqlAgentSettings(): Promise<AgentSetting[]> {
  return request<AgentSetting[]>('/admin/v1/agents/sql-interface/settings')
}

export async function saveSqlAgentSetting(
  payload: AgentSettingPayload
): Promise<AgentSetting> {
  return request<AgentSetting>('/admin/v1/agents/sql-interface/settings', {
    method: 'PUT',
    body: JSON.stringify(payload)
  })
}
