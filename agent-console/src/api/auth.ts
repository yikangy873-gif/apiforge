import { request } from './client'
import type { LoginPayload, SessionResponse } from '@/types/auth'

export async function login(payload: LoginPayload): Promise<SessionResponse> {
  return request<SessionResponse>('/admin/v1/session', {
    method: 'POST',
    body: JSON.stringify(payload)
  })
}

export async function getSession(): Promise<SessionResponse> {
  return request<SessionResponse>('/admin/v1/session', {
    method: 'GET'
  })
}

export async function logout(): Promise<void> {
  return request<void>('/admin/v1/session', {
    method: 'DELETE'
  })
}
