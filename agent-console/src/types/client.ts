export interface Client {
  id: string
  name: string
  tenantIds: string[]
  modelProfileIds: string[]
  enabled: boolean
  maxConcurrent: number // 1..2
  agentIds: string[] // ["sql-interface"]
  version: number
  createdAt: string
}

export interface ClientCreatePayload {
  name: string
  tenantIds: string[]
  modelProfileIds: string[]
  enabled: boolean
  maxConcurrent: number
}

export interface ClientUpdatePayload {
  name: string
  tenantIds: string[]
  modelProfileIds: string[]
  enabled: boolean
  maxConcurrent: number
  version: number
}

export interface ClientWithCredential {
  client: Client
  credential: string
}
