export interface LoginPayload {
  username: string
  password: string
}

export interface SessionResponse {
  username: string
  csrfToken: string
}

export interface AuthState {
  isAuthenticated: boolean
  username: string | null
  csrfToken: string | null
  checked: boolean
}
