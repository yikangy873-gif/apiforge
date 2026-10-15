import { request } from './client'
import type {
  Connection,
  ConnectionFormData,
  ConnectionTestResult
} from '@/types/connection'

export async function listConnections(): Promise<Connection[]> {
  return request<Connection[]>('/admin/v1/model-connections')
}

export async function createConnection(data: ConnectionFormData): Promise<Connection> {
  const { id: _id, version: _version, ...payload } = data
  return request<Connection>('/admin/v1/model-connections', {
    method: 'POST',
    body: JSON.stringify(payload)
  })
}

export async function updateConnection(
  id: string,
  data: ConnectionFormData
): Promise<Connection> {
  const { id: _id, ...payload } = data
  return request<Connection>(`/admin/v1/model-connections/${encodeURIComponent(id)}`, {
    method: 'PUT',
    body: JSON.stringify(payload)
  })
}

export async function deleteConnection(id: string, version: number): Promise<void> {
  return request<void>(`/admin/v1/model-connections/${encodeURIComponent(id)}`, {
    method: 'DELETE',
    params: { version }
  })
}

export async function testConnection(
  id: string,
  kind: 'connection' | 'output'
): Promise<ConnectionTestResult> {
  return request<ConnectionTestResult>(
    `/admin/v1/model-connections/${encodeURIComponent(id)}/test`,
    {
      method: 'POST',
      body: JSON.stringify({ kind })
    }
  )
}
