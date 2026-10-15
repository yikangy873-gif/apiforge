export interface AgentInfo {
  id: string
  name: string
  available: boolean
  contractVersion: string
}

export interface AgentSetting {
  clientId: string
  tenantId: string
  modelProfileId: string
  enabled: boolean
  version: number
}

export interface AgentSettingPayload {
  clientId: string
  tenantId: string
  modelProfileId: string
  enabled: boolean
  version?: number
}
