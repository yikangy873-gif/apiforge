import { describe, expect, it } from 'vitest'
import { endpointStamp, executionStamp } from './stamp'
import { configOf } from './publishedState'
import type { Endpoint, EndpointInput } from './types'

const base: EndpointInput = { name: 'query', path: '/query', method: 'POST', datasourceId: 'ds', jsonExample: '', params: [], sql: 'SELECT 1', timeoutSec: 5, maxReturnRows: 1000, maxAffectedRows: 1 }
describe('table selections are editor context', () => {
  it('marks selections dirty without changing execution identity', () => {
    const selected = { ...base, selectedTables: [{ schema: 'public', name: 'ids_order' }] }
    expect(endpointStamp(selected)).not.toBe(endpointStamp(base))
    expect(executionStamp(selected)).toBe(executionStamp(base))
  })
  it('restores independent table selection objects from endpoint details', () => {
    const saved = { ...base, selectedTables: [{ schema: 'public', name: 'ids_order' }] } as Endpoint
    const restored = configOf(saved)
    expect(restored.selectedTables).toEqual(saved.selectedTables)
    expect(restored.selectedTables).not.toBe(saved.selectedTables)
  })
})
