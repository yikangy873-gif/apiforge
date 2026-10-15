export interface ApiErrorPayload {
  code: string
  message: string
  requestId: string
}

export class ApiError extends Error {
  code: string
  requestId: string
  status: number

  constructor(status: number, payload?: Partial<ApiErrorPayload>) {
    super(payload?.message || `HTTP ${status}`)
    this.name = 'ApiError'
    this.status = status
    this.code = payload?.code || `HTTP_${status}`
    this.requestId = payload?.requestId || ''
  }
}
