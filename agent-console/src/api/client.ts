import { useAuthStore } from '@/stores/auth'
import { ApiError, type ApiErrorPayload } from '@/types/api'

type UnauthorizedHandler = () => void
const unauthorizedHandlers: UnauthorizedHandler[] = []

export function onUnauthorized(handler: UnauthorizedHandler) {
  unauthorizedHandlers.push(handler)
  return () => {
    const idx = unauthorizedHandlers.indexOf(handler)
    if (idx !== -1) unauthorizedHandlers.splice(idx, 1)
  }
}

function notifyUnauthorized() {
  const authStore = useAuthStore()
  authStore.clearSession()
  for (const handler of unauthorizedHandlers) {
    try {
      handler()
    } catch {
      // ignore handler errors
    }
  }
}

export interface RequestOptions extends RequestInit {
  params?: Record<string, string | number | boolean | undefined | null>
}

export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const { params, headers: customHeaders, ...fetchInit } = options
  const method = (fetchInit.method || 'GET').toUpperCase()

  let url = path
  if (params) {
    const searchParams = new URLSearchParams()
    for (const [key, value] of Object.entries(params)) {
      if (value !== undefined && value !== null) {
        searchParams.append(key, String(value))
      }
    }
    const queryString = searchParams.toString()
    if (queryString) {
      url += (url.includes('?') ? '&' : '?') + queryString
    }
  }

  const headers: Record<string, string> = {
    Accept: 'application/json',
    ...(customHeaders as Record<string, string>)
  }

  // Include Content-Type if sending body
  if (fetchInit.body && typeof fetchInit.body === 'string') {
    headers['Content-Type'] = 'application/json'
  }

  // Attach X-CSRF-Token for mutating methods
  const authStore = useAuthStore()
  const csrfToken = authStore.getCsrfToken()
  if (['POST', 'PUT', 'DELETE', 'PATCH'].includes(method) && csrfToken) {
    headers['X-CSRF-Token'] = csrfToken
  }

  const response = await fetch(url, {
    ...fetchInit,
    headers,
    credentials: 'same-origin'
  })

  if (response.status === 401) {
    notifyUnauthorized()
    let errorPayload: ApiErrorPayload | undefined
    try {
      errorPayload = (await response.json()) as ApiErrorPayload
    } catch {
      // ignore JSON parse error on 401
    }
    throw new ApiError(401, errorPayload || {
      code: 'UNAUTHORIZED',
      message: '会话已过期或未登录，请重新登录',
      requestId: ''
    })
  }

  if (response.status === 204) {
    return undefined as unknown as T
  }

  if (!response.ok) {
    let errorPayload: ApiErrorPayload | undefined
    try {
      errorPayload = (await response.json()) as ApiErrorPayload
    } catch {
      // non-JSON error
    }
    throw new ApiError(response.status, errorPayload)
  }

  // Parse JSON response
  const contentType = response.headers.get('content-type')
  if (contentType && contentType.includes('application/json')) {
    return (await response.json()) as T
  }

  return (await response.text()) as unknown as T
}
