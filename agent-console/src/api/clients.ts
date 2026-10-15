import { request } from './client'
import type {
  Client,
  ClientCreatePayload,
  ClientUpdatePayload,
  ClientWithCredential
} from '@/types/client'

export async function listClients(): Promise<Client[]> {
  return request<Client[]>('/admin/v1/clients')
}

export async function createClient(
  payload: ClientCreatePayload
): Promise<ClientWithCredential> {
  return request<ClientWithCredential>('/admin/v1/clients', {
    method: 'POST',
    body: JSON.stringify(payload)
  })
}

export async function updateClient(
  id: string,
  payload: ClientUpdatePayload
): Promise<Client> {
  return request<Client>(`/admin/v1/clients/${encodeURIComponent(id)}`, {
    method: 'PUT',
    body: JSON.stringify(payload)
  })
}

export async function rotateClientCredential(
  id: string,
  version: number
): Promise<ClientWithCredential> {
  return request<ClientWithCredential>(
    `/admin/v1/clients/${encodeURIComponent(id)}/rotate`,
    {
      method: 'POST',
      body: JSON.stringify({ version })
    }
  )
}

export async function deleteClient(id: string, version: number): Promise<void> {
  return request<void>(`/admin/v1/clients/${encodeURIComponent(id)}`, {
    method: 'DELETE',
    params: { version }
  })
}
