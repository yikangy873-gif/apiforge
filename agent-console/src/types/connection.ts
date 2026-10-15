export type Protocol = 'chat_completions' | 'responses'
export type AuthMode = 'bearer' | 'none'
export type OutputMode = 'json_schema' | 'json_object' | 'text'
export type ReasoningEffort = '' | 'low' | 'medium' | 'high'
export type TestStatus = 'untested' | 'passed' | 'failed'

export interface Connection {
  id: string
  name: string
  protocol: Protocol
  baseUrl: string
  modelId: string
  authMode: AuthMode
  outputMode: OutputMode
  timeoutSec: number
  maxOutputTokens: number
  reasoningEffort: ReasoningEffort
  enabled: boolean
  credentialConfigured: boolean
  connectionTest: TestStatus
  outputTest: TestStatus
  testedAt: string | null
  version: number
}

export interface ConnectionFormData {
  id?: string
  name: string
  protocol: Protocol
  baseUrl: string
  modelId: string
  authMode: AuthMode
  apiKey?: string
  clearApiKey?: boolean
  outputMode: OutputMode
  timeoutSec: number
  maxOutputTokens: number
  reasoningEffort: ReasoningEffort
  enabled: boolean
  version?: number
}

export interface ConnectionTestResult {
  passed: boolean
  message: string
  latencyMs: number
}
